"""chat/cancel must target one task, never the whole Core by accident.

The Shell sends the task id it remembers; an empty string is a bookkeeping slip, not
"stop everything". Before this guard, ``if task_id:`` turned "" into a request that
cancelled every running session.
"""

import os
import sys
import unittest
from unittest import mock

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "src"))

from agent_core.rpc.server import RpcServer  # noqa: E402


def _fake_task():
    task = mock.Mock()
    task.cancel = mock.Mock()
    return task


class TestCancel(unittest.TestCase):

    def _server(self, tasks):
        # Bypass __init__: _cancel only touches the task table.
        server = object.__new__(RpcServer)
        server._tasks = tasks
        server._cancelling_tasks = set()
        server.executions = mock.Mock()
        return server

    def test_empty_task_id_does_not_cancel_everything(self):
        first, second = _fake_task(), _fake_task()

        self._server({"a": first, "b": second})._cancel("")

        first.cancel.assert_not_called()
        second.cancel.assert_not_called()

    def test_known_task_id_cancels_only_that_task(self):
        first, second = _fake_task(), _fake_task()

        self._server({"a": first, "b": second})._cancel("a")

        first.cancel.assert_called_once()
        second.cancel.assert_not_called()

    def test_unknown_task_id_cancels_nothing(self):
        first = _fake_task()

        self._server({"a": first})._cancel("nope")

        first.cancel.assert_not_called()

    def test_repeated_cancel_does_not_interrupt_cleanup(self):
        task = _fake_task()
        server = self._server({"a": task})
        server._cancel("a")
        server._cancel("a")
        task.cancel.assert_called_once()

    def test_cancel_is_forwarded_to_shell(self):
        server = self._server({"a": _fake_task()})
        server._cancel("a")
        server.executions.cancel_task.assert_called_once_with("a")

    def test_missing_task_id_cancels_all_remaining_tasks(self):
        first, second = _fake_task(), _fake_task()

        self._server({"a": first, "b": second})._cancel(None)

        first.cancel.assert_called_once()
        second.cancel.assert_called_once()


if __name__ == "__main__":
    unittest.main()
