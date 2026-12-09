"""librespot goes back to the default oom_score_adj, instead of the daemon's -1000 (see supervise-daemon.sh)."""

import asyncio
import errno
import logging
import os
from unittest.mock import MagicMock

import pytest

from src import librespot_bridge
from src.librespot_bridge import LibrespotBridge, _reset_oom_score_adj


def test_reset_oom_score_adj_writes_the_default(tmp_path):
    (tmp_path / "4242").mkdir()
    (tmp_path / "4242" / "oom_score_adj").write_text("-1000\n")

    _reset_oom_score_adj(4242, proc_root=str(tmp_path))

    assert (tmp_path / "4242" / "oom_score_adj").read_text() == "0\n"


def test_reset_oom_score_adj_of_a_process_that_is_gone_does_not_raise(tmp_path, caplog):
    _reset_oom_score_adj(4242, proc_root=str(tmp_path))

    assert not [r for r in caplog.records if r.levelno >= logging.WARNING]


@pytest.mark.parametrize("error", [errno.ESRCH, errno.EINVAL], ids=["ESRCH", "EINVAL"])
def test_reset_oom_score_adj_of_a_process_that_is_exiting_is_no_warning(monkeypatch, caplog, error):
    # The process has gone (ESRCH) or is exiting (EINVAL on older kernels) between the spawn and the write.
    def refuse(*args, **kwargs):
        raise OSError(error, os.strerror(error))

    monkeypatch.setattr(librespot_bridge, "open", refuse, raising=False)

    _reset_oom_score_adj(4242)

    assert not [r for r in caplog.records if r.levelno >= logging.WARNING]


def test_a_reset_oom_score_adj_that_fails_otherwise_is_a_warning(tmp_path, caplog):
    # Not a writable file (as a denied write would be): logged so it shows in daemon.log, never raised.
    (tmp_path / "4242" / "oom_score_adj").mkdir(parents=True)

    _reset_oom_score_adj(4242, proc_root=str(tmp_path))

    assert [r.levelno for r in caplog.records] == [logging.WARNING]
    assert "Could not reset oom_score_adj of pid 4242 to 0" in caplog.text


async def test_a_spawned_librespot_gets_the_default_oom_score_adj(tmp_path, monkeypatch):
    binary = tmp_path / "librespot"
    binary.write_text("")
    bridge = LibrespotBridge(binary_path=str(binary), cache_dir=str(tmp_path / "cache"), mock_mode=False)
    process = MagicMock(pid=4242, stdout=None, stderr=None, returncode=None)
    spawned = []

    async def create_subprocess_exec(*cmd, **kwargs):
        spawned.append(cmd[0])
        return process

    async def no_kill():
        return None

    reset = []
    monkeypatch.setattr(librespot_bridge.asyncio, "create_subprocess_exec", create_subprocess_exec)
    monkeypatch.setattr(librespot_bridge, "_reset_oom_score_adj", lambda pid: reset.append(pid))
    monkeypatch.setattr(bridge, "_kill_process", no_kill)
    monkeypatch.setattr(bridge, "detect_wlan_ip", lambda: None)
    monkeypatch.setattr(bridge, "has_cached_credentials", lambda: False)
    monkeypatch.setattr(bridge, "get_status", dict)

    await bridge._restart_process_unlocked()
    await asyncio.sleep(0)

    assert spawned == [str(binary)]
    assert reset == [4242]
