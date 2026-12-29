import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import call, patch

spec = importlib.util.spec_from_file_location("macos", sys.argv.pop())
mac = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mac)
ID = "sb-" + "a" * 32


class MacHostTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.vm = self.root / ID
        self.lease = dict(id=ID, owner="ci", network="user", pool="macos",
                          cpu=2, ram=1024, disk=4, expires=4000000000)
        self.guest = dict(lease=self.lease, mac="02:aa:aa:aa:aa:aa", userData="test")
        self.base = self.root / "base.qcow2"
        self.base.touch(mode=0o400)
        self.mac = dict(directory=str(self.root), architecture="aarch64",
                        acceleration="auto", qemuPrefix=str(self.root))
        self.binaries = mac.QemuTools(Path("qemu-system-aarch64"), Path("qemu-img"),
                                      self.root, "tcg")
        self.request = dict(mac=self.mac, owner="ci", maxVMs=1)

    def invoke(self, action, data):
        return mac.dispatch(self.root, dict(self.request, action=action, data=data))

    def stopped(self):
        self.vm.mkdir()
        mac.save(self.vm, self.lease)
        (self.vm / "root.qcow2").touch()
        (self.vm / "seed.iso").touch()

    def test_preview_checks_capacity_without_creating_a_guest(self):
        data = dict(image=self.base.name, guests=[self.guest])
        with patch.object(mac, "tools", return_value=self.binaries), \
                patch.object(mac, "capacity") as capacity, \
                patch.object(mac, "run", return_value='{"virtual-size": 1024}'):
            self.invoke("preview", data)
            capacity.assert_called_once()
            self.assertEqual(list(self.root.iterdir()), [self.base])
            self.stopped()
            with self.assertRaisesRegex(ValueError, "slots"):
                self.invoke("create", data)

    def test_doctor_checks_one_default_guest_without_reserving_the_last_slot(self):
        self.stopped()
        self.request.update(maxVMs=2)
        data = dict(images=[self.base.name], ram=512, disk=5)
        with patch.object(mac, "tools", return_value=self.binaries), \
                patch.object(mac, "capacity") as capacity, \
                patch.object(mac, "run", return_value='{"virtual-size": 1024}'):
            self.assertEqual(self.invoke("doctor", data), "QEMU aarch64 (tcg)")
            capacity.assert_called_once_with(self.root, [self.lease], 1, 512, 5)
        self.assertCountEqual(self.root.iterdir(), [self.base, self.vm])
        self.assertEqual(mac.read(self.vm), self.lease)

    def test_doctor_and_preview_count_full_directory_across_owners(self):
        self.stopped()
        doctor = dict(images=[self.base.name], ram=1024, disk=4)
        with patch.object(mac, "tools", return_value=self.binaries), \
                patch.object(mac, "capacity"), \
                patch.object(mac, "run", return_value='{"virtual-size": 1024}'):
            for owner in ("ci", "other"):
                self.request.update(owner=owner)
                lease = dict(self.lease, id="sb-" + "b" * 32, owner=owner)
                preview = dict(image=self.base.name, guests=[dict(self.guest, lease=lease)])
                self.assert_no_slots(owner, doctor, preview)
        self.assertCountEqual(self.root.iterdir(), [self.base, self.vm])
        self.assertEqual(mac.read(self.vm), self.lease)

    def assert_no_slots(self, owner, doctor, preview):
        for action, data in (("doctor", doctor), ("preview", preview)):
            with self.subTest(owner=owner, action=action), self.assertRaisesRegex(ValueError, "slots"):
                self.invoke(action, data)

    def test_read_only_standalone_base_must_fit(self):
        with patch.object(mac, "run", return_value='{"virtual-size": 4294967296}'):
            with self.assertRaisesRegex(ValueError, "disk"):
                mac.base_image(self.root, "qemu-img", self.base.name, 3)
        with patch.object(mac, "run", return_value='{"backing-filename": "untrusted"}'):
            with self.assertRaisesRegex(ValueError, "standalone"):
                mac.base_image(self.root, "qemu-img", self.base.name, 4)
        self.base.chmod(0o600)
        with self.assertRaisesRegex(ValueError, "write permissions"):
            mac.base_image(self.root, "qemu-img", self.base.name, 4)

    def test_native_hvf_and_emulation_selection(self):
        with patch.object(mac.os, "access", return_value=True), \
                patch.object(Path, "is_file", return_value=True), \
                patch.object(mac.platform, "machine", return_value="arm64"), \
                patch.object(mac, "run", side_effect=["1", "hvf tcg", "0", "hvf tcg", "tcg"]):
            self.assertEqual(mac.tools(self.mac), (self.root / "bin/qemu-system-aarch64",
                                                   self.root / "bin/qemu-img",
                                                   self.root / "share/qemu", "hvf"))
            self.assertEqual(mac.tools(self.mac).accel, "tcg")
            self.mac.update(architecture="x86_64")
            self.assertEqual(mac.tools(self.mac).accel, "tcg")
            self.mac.update(acceleration="hvf")
            with self.assertRaisesRegex(ValueError, "HVF unavailable"):
                mac.tools(self.mac)

    def test_launch_uses_a_private_socket_and_dhcp_seed(self):
        self.vm.mkdir()
        calls = []

        def capture(*args, **kwargs):
            calls.append(args)
            if "makehybrid" in args:
                source = Path(args[-1])
                self.assertIn(ID, (source / "meta-data").read_text())
                self.assertIn("dhcp4: true", (source / "network-config").read_text())
                self.assertEqual((source / "user-data").read_text(), "test")

        with patch.object(mac, "entry", return_value={"running": True}), \
                patch.object(mac, "run", side_effect=capture):
            mac.launch(self.vm, self.guest, self.base, self.binaries)
        self.assertIn(self.base, calls[0])
        self.assertIn("cidata", calls[1])
        self.assertIn("edk2-aarch64-code.fd", calls[2])
        self.assertIn(f"user,id=n0,hostfwd=unix:{self.vm}/ssh.sock-:22", calls[2])
        self.assertIn("cortex-a72", calls[2])
        self.assertNotIn("test", calls[2])
        self.assertEqual(list(self.vm.iterdir()), [])

    def test_headless_x86_boot_provides_vga_for_grub(self):
        self.vm.mkdir()
        binaries = self.binaries._replace(binary=Path("qemu-system-x86_64"))
        with patch.object(mac, "entry", return_value={"running": True}), \
                patch.object(mac, "run") as run:
            mac.launch(self.vm, self.guest, self.base, binaries)
        args = run.call_args.args
        self.assertIn("q35", args)
        self.assertIn("VGA", args)
        self.assertEqual(args[args.index("-display") + 1], "none")
        self.assertNotIn("edk2-aarch64-code.fd", args)

    def test_failed_launch_rolls_back_only_the_new_directories(self):
        other = dict(self.guest, lease=dict(self.lease, id="sb-" + "b"*32))
        with patch.object(mac, "launch", side_effect=[None, ValueError("failed")]):
            with self.assertRaisesRegex(ValueError, "failed"):
                mac.create(self.root, [self.guest, other], self.base, self.binaries)
        self.assertEqual(list(self.root.iterdir()), [self.base])

    def test_list_reads_all_leases_in_order_but_only_queries_owned_guests(self):
        self.stopped()
        other = self.root / ("sb-" + "b" * 32)
        other.mkdir()
        mac.save(other, dict(self.lease, id=other.name, owner="other"))
        with patch.object(mac, "read", wraps=mac.read) as read, \
                patch.object(mac, "entry", return_value={"running": False}) as entry:
            self.assertEqual(self.invoke("list", {}), [{"running": False}])
            self.assertEqual(read.call_args_list, [call(self.vm), call(other)])
            entry.assert_called_once_with(self.vm, self.lease)

    def test_extend_checks_the_current_lease_and_expiry_before_querying_the_guest(self):
        self.stopped()
        data = dict(lease=self.lease, expires=self.lease["expires"] + 60)
        with patch.object(mac, "entry", return_value={"running": True}) as entry, \
                patch.object(mac.time, "time", return_value=self.lease["expires"]) as now:
            with self.assertRaisesRegex(ValueError, "Sandbox lease changed or expired"):
                self.invoke("extend", data)
            now.return_value -= 1
            with self.assertRaisesRegex(ValueError, "Sandbox lease changed or expired"):
                self.invoke("extend", dict(data, lease=dict(self.lease, ram=512)))
            entry.assert_not_called()
            self.assertEqual(mac.read(self.vm), self.lease)
            self.invoke("extend", data)
            entry.assert_called_once_with(self.vm, self.lease)
        self.assertEqual(mac.read(self.vm), dict(self.lease, expires=data["expires"]))

    def test_find_hides_absent_deleted_and_foreign_leases(self):
        self.assertIsNone(self.invoke("find", ID))
        self.stopped()
        self.request.update(owner="other")
        with patch.object(mac, "entry") as entry:
            self.assertIsNone(self.invoke("find", ID))
            entry.assert_not_called()
        self.request.update(owner="ci")
        self.invoke("destroy", self.lease)
        self.assertIsNone(self.invoke("find", ID))

    def test_find_reports_incomplete_lease_as_a_host_failure(self):
        self.vm.mkdir()
        with self.assertRaises(FileNotFoundError):
            self.invoke("find", ID)

    def test_explicit_owner_and_current_lease_required_for_cleanup(self):
        self.stopped()
        self.assertFalse(self.invoke("find", ID)["running"])
        self.request.update(owner="other")
        self.assertEqual(self.invoke("list", {}), [])
        with self.assertRaisesRegex(ValueError, "not found"):
            self.invoke("destroy", self.lease)
        self.request.update(owner="ci")
        with self.assertRaisesRegex(ValueError, "lease changed"):
            self.invoke("destroy", dict(self.lease, expires=1))
        self.assertTrue(self.vm.exists())
        self.invoke("destroy", self.lease)
        self.assertEqual(list(self.root.iterdir()), [self.base])

    def test_uncertain_identity_and_unexpected_files_prevent_deletion(self):
        self.stopped()
        pid = self.vm / "pid"
        pid.write_text("1")
        with self.assertRaisesRegex(ValueError, "verify QEMU"):
            self.invoke("destroy", self.lease)
        pid.unlink()
        (self.vm / "qmp").symlink_to(self.base)
        with self.assertRaisesRegex(ValueError, "Unexpected sandbox files"):
            self.invoke("destroy", self.lease)
        self.assertTrue(self.base.is_file())
        self.assertTrue((self.vm / "root.qcow2").is_file())

    def test_wrong_qmp_uuid_never_receives_quit(self):
        self.stopped()
        with patch.object(mac.socket, "socket") as sock, \
                patch.object(mac, "qmp", side_effect=[{}, {"UUID": "0"*32}]) as qmp:
            stream = sock.return_value.__enter__.return_value.makefile.return_value.__enter__.return_value
            stream.readline.return_value = b'{"QMP":{}}'
            with self.assertRaisesRegex(ValueError, "UUID"):
                self.invoke("destroy", self.lease)
            self.assertEqual([c.args[1] for c in qmp.call_args_list], ["qmp_capabilities", "query-uuid"])
        self.assertTrue((self.vm / "root.qcow2").exists())


if __name__ == "__main__":
    unittest.main()
