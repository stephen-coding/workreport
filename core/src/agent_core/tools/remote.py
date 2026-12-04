"""Shell-side tool definitions and the remote invocation proxy.

The IDE shell owns file system, PSI and git capabilities; the Core only
schedules them. Every tool whose ``remote`` flag is true is forwarded via the
``tool/invoke`` notification and answered with a ``tool/result`` request.
"""

from typing import Any, Awaitable, Callable, Dict, List

from agent_core.protocol import Permission, ToolCall, ToolDef, ToolResult

InvokeFn = Callable[[ToolCall], Awaitable[ToolResult]]


def _schema(properties: Dict[str, Any], required: List[str] = None) -> Dict[str, Any]:
    return {"type": "object", "properties": properties, "required": required or []}


# Read-only tools, the edit set and the terminal tool.
# 只读工具 + 编辑工具 + 终端工具。
SHELL_TOOLS: List[ToolDef] = [
    ToolDef(
        name="read_file",
        description=("读取项目文本文件并记录本任务、本代理的文件版本。可选行范围（1 起始，含两端），返回带行号的文本。"
                     "超过 4 MiB、二进制或未保存文档会拒绝读取；读取失败不能视为空文件。"),
        parameters=_schema(
            {
                "path": {"type": "string", "description": "文件路径，相对项目根或绝对路径"},
                "start_line": {"type": "integer", "minimum": 1, "description": "起始行（可选）"},
                "end_line": {"type": "integer", "minimum": 1, "description": "结束行（可选）"},
            },
            ["path"],
        ),
        permission=Permission.AUTO,
        timeout_sec=15,
    ),
    ToolDef(
        name="list_dir",
        description="列出目录下的文件与子目录（不递归），用于了解项目结构。",
        parameters=_schema(
            {"path": {"type": "string", "description": "目录路径，相对项目根或绝对路径；缺省为项目根"}}
        ),
        permission=Permission.AUTO,
        timeout_sec=15,
    ),
    ToolDef(
        name="search_code",
        description="在项目内按正则表达式搜索文本，返回匹配的文件与行号（默认最多 50 条）。",
        parameters=_schema(
            {
                "pattern": {"type": "string", "description": "正则表达式"},
                "path": {"type": "string", "description": "限定搜索目录（可选）"},
                "max_results": {"type": "integer", "minimum": 1, "maximum": 200,
                                "description": "最多结果数，默认 50"},
            },
            ["pattern"],
        ),
        permission=Permission.AUTO,
        timeout_sec=30,
    ),
    ToolDef(
        name="git_log",
        description="获取指定日期范围内的 Git 提交记录（hash、作者、日期、说明）。",
        parameters=_schema(
            {
                "start_date": {"type": "string", "description": "起始日期 yyyy-MM-dd"},
                "end_date": {"type": "string", "description": "结束日期 yyyy-MM-dd"},
            },
            ["start_date", "end_date"],
        ),
        permission=Permission.AUTO,
        timeout_sec=30,
    ),
    ToolDef(
        name="git_diff",
        description="查看工作区未提交的变更（git diff），可指定路径。",
        parameters=_schema(
            {"path": {"type": "string", "description": "限定文件或目录（可选）"}}
        ),
        permission=Permission.AUTO,
        timeout_sec=30,
    ),
    ToolDef(
        name="write_file",
        description=("新建或整体覆盖文本文件，内容需完整。覆盖已有文件前必须由本代理 read_file，"
                     "或提供已知原始字节的 expected_hash；新建时路径必须不存在。"
                     "按有效权限进行预览确认，成功写入记入持久化变更账本；版本变化时须重新读取。"),
        parameters=_schema(
            {
                "path": {"type": "string", "description": "文件路径，相对项目根或绝对路径"},
                "content": {"type": "string", "description": "完整文件内容"},
                "expected_hash": {"type": "string", "pattern": "^[a-f0-9]{64}$",
                                  "description": "可选：修改前原始文件字节的 SHA-256；省略时使用本代理最近读取或成功编辑的版本"},
            },
            ["path", "content"],
        ),
        permission=Permission.PREVIEW,
        timeout_sec=30,
    ),
    ToolDef(
        name="edit_file",
        description=(
            "在已有文件中做精确文本替换。old_string 必须与文件内容完全一致（含缩进）且唯一，"
            "replace_all=true 时替换全部匹配。修改前必须由本代理 read_file，或提供原始字节的 expected_hash；"
            "文件版本变化时须重新读取，不能用旧片段盲目重试。"
        ),
        parameters=_schema(
            {
                "path": {"type": "string", "description": "文件路径"},
                "old_string": {"type": "string", "description": "待替换的原文片段"},
                "new_string": {"type": "string", "description": "替换后的新片段"},
                "replace_all": {"type": "boolean", "description": "是否替换全部匹配，默认 false"},
                "expected_hash": {"type": "string", "pattern": "^[a-f0-9]{64}$",
                                  "description": "可选：修改前原始文件字节的 SHA-256；省略时使用本代理最近读取或成功编辑的版本"},
            },
            ["path", "old_string", "new_string"],
        ),
        permission=Permission.PREVIEW,
        timeout_sec=30,
    ),
    ToolDef(
        name="delete_file",
        description=("删除文件，始终需要用户确认。删除前必须由本代理 read_file，或提供原始字节的 expected_hash。"
                     "文件版本变化时须重新读取；成功删除记入持久化变更账本。"),
        parameters=_schema(
            {"path": {"type": "string", "description": "要删除的文件路径"},
             "expected_hash": {"type": "string", "pattern": "^[a-f0-9]{64}$",
                               "description": "可选：删除前原始文件字节的 SHA-256；省略时使用本代理最近读取或成功编辑的版本"}},
            ["path"],
        ),
        permission=Permission.CONFIRM,
        timeout_sec=30,
    ),
    ToolDef(
        name="revert_file",
        description=("基于持久化变更日志，恢复本会话待处理文件的最后一次成功编辑。"
                     "不能撤销已 Keep 的记录或其他会话的改动；当前文件或未保存文档发生变化时拒绝覆盖。"),
        parameters=_schema(
            {"path": {"type": "string", "description": "要回退的文件路径"}},
            ["path"],
        ),
        permission=Permission.AUTO,
        timeout_sec=15,
    ),
    ToolDef(
        name="diagnostics",
        description=(
            "返回项目中当前的编译错误与检查告警（可选按路径过滤），最多 50 条。"
            "内容为 JSON：{count, truncated, items:[{file,line,column,severity,message,source}]}。"
            "只覆盖 IDE 已分析过的文件；修改代码后用它确认问题是否消失。"
        ),
        parameters=_schema(
            {
                "path": {"type": "string", "description": "文件或目录（可选，缺省为整个项目）"},
                "severity": {"type": "string", "enum": ["error", "warning", "all"],
                             "description": "过滤级别，默认 all（error + warning）"},
            }
        ),
        permission=Permission.AUTO,
        timeout_sec=30,
    ),
    ToolDef(
        name="run_command",
        description=(
            "在项目目录执行一条 shell 命令并返回输出（默认 120 秒超时）。"
            "白名单内的构建/测试/只读命令直接执行，其余命令需要用户确认；"
            "删除、推送、格式化磁盘等危险命令一律拒绝——删除文件请改用 delete_file。"
        ),
        parameters=_schema(
            {
                "command": {"type": "string", "description": "完整命令行，例如 mvn -q test"},
                "cwd": {"type": "string", "description": "相对项目根的子目录（可选）"},
                "timeout_sec": {"type": "integer", "minimum": 1, "maximum": 600,
                                "description": "超时秒数，默认 120"},
            },
            ["command"],
        ),
        # Fallback only: the server rewrites this per call from the command policy.
        # 这里的 permission 只是兜底值，实际下发的是 server 按白名单计算出的生效值。
        permission=Permission.CONFIRM,
        timeout_sec=120,
    ),
]


class RemoteToolProxy:
    """Adapts a shell-side tool into a registry handler."""

    def __init__(self, invoke: InvokeFn, manages_timeout: bool = False) -> None:
        self._invoke = invoke
        self.manages_timeout = manages_timeout

    async def __call__(self, call: ToolCall) -> ToolResult:
        return await self._invoke(call)
