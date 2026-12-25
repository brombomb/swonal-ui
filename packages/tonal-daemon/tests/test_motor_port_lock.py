"""The daemon makes the motor port root-only again before every open.

The boot script locks /dev/ttyACM0 to root:root 0600 once, but a board that drops off USB and comes
back gets a new device node with Android's default owner and mode (radio:system 0660 on a Tonal V1).
"""

import logging
import os
import stat
from types import SimpleNamespace

import pytest

import src.motor_bridge as motor_bridge_mod
import swolectl.transport
from src.motor_bridge import MotorBridge

ROOT_ONLY = (0, 0, 0o600)
ANDROID_DEFAULT = (1001, 1000, 0o660)  # radio:system


class FakeNode:
    """One device node, with os.stat / chown / chmod as the daemon (root) sees them."""

    def __init__(self, monkeypatch, owner_mode=ANDROID_DEFAULT, kind=stat.S_IFCHR, euid=0):
        self.uid, self.gid, self.mode = owner_mode
        self.kind = kind
        self.exists = True
        self.calls = []
        self.fail = None
        fake_os = SimpleNamespace(**{n: getattr(os, n) for n in dir(os) if not n.startswith("__")})
        fake_os.stat = self.stat
        fake_os.chown = self.chown
        fake_os.chmod = self.chmod
        fake_os.geteuid = lambda: euid
        monkeypatch.setattr(motor_bridge_mod, "os", fake_os)

    def stat(self, path, *args, **kwargs):
        if not self.exists:
            raise FileNotFoundError(2, "No such file or directory", path)
        return SimpleNamespace(st_mode=self.kind | self.mode, st_uid=self.uid, st_gid=self.gid)

    def chown(self, path, uid, gid):
        self.calls.append(("chown", path, uid, gid))
        if self.fail is not None:
            raise self.fail
        self.uid, self.gid = uid, gid

    def chmod(self, path, mode):
        self.calls.append(("chmod", path, mode))
        self.mode = mode

    @property
    def owner_mode(self):
        return (self.uid, self.gid, self.mode)


def _real_controller(monkeypatch, opened):
    """The controller the daemon builds on hardware, with only pyserial's open replaced."""

    def open_serial(port):
        opened.append(port)
        return swolectl.transport.MemoryTransport()

    monkeypatch.setattr(swolectl.transport, "SerialTransport", open_serial)
    bridge = MotorBridge({"serial": {"port": "/dev/ttyACM0"}, "safety": {}})
    return bridge


@pytest.mark.parametrize("port", ["/dev/ttyACM0", "/dev/ttyACM1"])
def test_a_re_created_port_is_locked_before_it_is_opened(monkeypatch, caplog, port):
    opened: list = []
    bridge = _real_controller(monkeypatch, opened)
    node = FakeNode(monkeypatch)
    owner_mode_at_open: list = []
    monkeypatch.setattr(
        swolectl.transport,
        "SerialTransport",
        lambda path: owner_mode_at_open.append(node.owner_mode)
        or swolectl.transport.MemoryTransport(),
    )
    ctrl = bridge._make_controller(port)
    assert node.calls == []  # building the controller opens nothing
    with caplog.at_level(logging.WARNING):
        ctrl.open()
    try:
        assert node.calls == [("chown", port, 0, 0), ("chmod", port, 0o600)]
        assert owner_mode_at_open == [ROOT_ONLY]
        assert "was not root-only (owner 1001:1000, mode 0660" in caplog.text
    finally:
        ctrl.close()


def test_every_open_checks_the_port_again(monkeypatch):
    """The same controller opened twice: the node may be a new one the second time."""
    opened: list = []
    bridge = _real_controller(monkeypatch, opened)
    node = FakeNode(monkeypatch)
    ctrl = bridge._make_controller("/dev/ttyACM0")
    ctrl.open()
    ctrl.close()
    node.uid, node.gid, node.mode = ANDROID_DEFAULT
    ctrl.open()
    ctrl.close()
    assert node.owner_mode == ROOT_ONLY and len(node.calls) == 4
    assert opened == ["/dev/ttyACM0", "/dev/ttyACM0"]


def test_a_locked_port_is_left_alone(monkeypatch, caplog):
    node = FakeNode(monkeypatch, ROOT_ONLY)
    motor_bridge_mod._lock_motor_port("/dev/ttyACM0")
    assert node.calls == [] and caplog.text == ""


@pytest.mark.parametrize("why", ["not_a_device", "not_root", "missing"])
def test_nothing_is_changed_off_the_tonal(monkeypatch, caplog, why):
    node = FakeNode(
        monkeypatch,
        kind=stat.S_IFREG if why == "not_a_device" else stat.S_IFCHR,
        euid=501 if why == "not_root" else 0,
    )
    node.exists = why != "missing"
    motor_bridge_mod._lock_motor_port("/dev/ttyACM0")
    assert node.calls == [] and caplog.text == ""


def test_a_lock_that_fails_never_stops_the_open(monkeypatch, caplog):
    """The reconnect has to open the port to send its disengage."""
    opened: list = []
    bridge = _real_controller(monkeypatch, opened)
    node = FakeNode(monkeypatch)
    node.fail = PermissionError(1, "Operation not permitted")
    ctrl = bridge._make_controller("/dev/ttyACM0")
    ctrl.open()
    try:
        assert opened == ["/dev/ttyACM0"]
        assert "Could not make motor port /dev/ttyACM0 root-only" in caplog.text
    finally:
        ctrl.close()
