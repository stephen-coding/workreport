"""Language policy: an explicit setting wins, ``auto`` follows the user, code is never translated."""

import unittest

from agent_core.agent.loop import language_instruction, run_chat
from agent_core.agent.session import Session
from agent_core.agent.subagent import SubagentService
from agent_core.llm.base import ChatResult
from agent_core.protocol import ChatConfig


UNTRANSLATED = "代码、命令、路径、JSON 键名与错误原文保留原样，不翻译"


class CapturingProvider:
    """Records the messages of the one round it answers."""

    def __init__(self):
        self.messages = []

    async def chat_stream(self, messages, tools, config, on_token, on_tool_call,
                          on_reasoning=None):
        self.messages = list(messages)
        return ChatResult(content="ok")


async def _sink(token: str) -> None:
    return None


class TestLanguageInstruction(unittest.TestCase):

    def test_explicit_chinese(self):
        text = language_instruction(ChatConfig(response_language="zh-CN"))
        self.assertIn("始终使用简体中文回答", text)
        self.assertIn(UNTRANSLATED, text)

    def test_explicit_english(self):
        text = language_instruction(ChatConfig(response_language="en"))
        self.assertIn("Always answer in English", text)
        self.assertNotIn("始终使用简体中文回答", text)
        self.assertIn(UNTRANSLATED, text)

    def test_auto_falls_back_to_chinese_locale(self):
        text = language_instruction(ChatConfig(response_language="auto", ui_locale="zh-CN"))
        self.assertIn("无法判断时使用简体中文", text)
        self.assertIn(UNTRANSLATED, text)

    def test_auto_falls_back_to_english_locale(self):
        text = language_instruction(ChatConfig(response_language="auto", ui_locale="en-US"))
        self.assertIn("when it is unclear, use English", text)
        self.assertIn(UNTRANSLATED, text)

    def test_blank_setting_behaves_like_auto(self):
        text = language_instruction(ChatConfig(response_language="", ui_locale="zh-TW"))
        self.assertIn("无法判断时使用简体中文", text)

    def test_explicit_user_request_outranks_the_rule(self):
        # The paragraph itself must say so: the setting is a default, not a muzzle.
        # 规则段落必须写明“用户明确的语言要求最高”，设置只是默认值。
        text = language_instruction(ChatConfig(response_language="en", ui_locale="zh-CN"))
        self.assertIn("用户明确的语言要求最高", text)


class TestLanguageReachesTheLoop(unittest.IsolatedAsyncioTestCase):

    async def test_system_prompt_carries_the_language_rule(self):
        provider = CapturingProvider()
        await run_chat(Session("lang#1"), "hi",
                       ChatConfig(response_language="en"), provider, _sink)
        system = provider.messages[0]
        self.assertEqual(system.role.value, "system")
        self.assertIn("Always answer in English", system.content)
        self.assertIn(UNTRANSLATED, system.content)

    async def test_base_prompt_is_kept_and_appended_to(self):
        provider = CapturingProvider()
        await run_chat(Session("lang#2"), "hi",
                       ChatConfig(response_language="zh-CN"), provider, _sink,
                       base_prompt="你是测试用主代理。")
        system = provider.messages[0]
        self.assertIn("你是测试用主代理。", system.content)
        self.assertIn("始终使用简体中文回答", system.content)

    async def test_subagent_default_prompt_follows_the_turn_rule(self):
        # The default subagent prompt used to hard-code Chinese; it now defers to the
        # turn-level language rule that every child loop appends.
        # 子代理默认提示词改为遵循本轮语言规则，不再硬编码中文。
        prompt = SubagentService._prompt_for(None)
        self.assertIn("语言遵循本轮语言规则", prompt)
        self.assertNotIn("用简洁中文给出结论", prompt)


if __name__ == "__main__":
    unittest.main()
