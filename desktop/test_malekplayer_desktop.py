import unittest
from malekplayer_desktop import create_receiver_qr_payload, local_ipv4_addresses, has_newer_desktop_build
from ultra_share_pc import decode_v2_discovery_offer
from urllib.parse import parse_qs, urlsplit


class DesktopGuiSmokeTests(unittest.TestCase):
    def test_update_check_ignores_development_and_same_build(self):
        self.assertFalse(has_newer_desktop_build("development", "abc123"))
        self.assertFalse(has_newer_desktop_build("abc123", "abc123"))
        self.assertTrue(has_newer_desktop_build("abc123", "def456"))

    def test_v2_phone_discovery_offer_uses_validated_source_and_wlan_route(self):
        payload = (
            "MPULTRA_OFFER|2|phone-id|MalekPlayer+Android|2|"
            "WIFI_DIRECT,192.168.49.1,38742,1,1,10|"
            "WLAN,192.168.1.25,38742,1,1,5"
        )
        self.assertEqual(
            ("192.168.1.25", 38742, "MalekPlayer Android"),
            decode_v2_discovery_offer(payload, "192.168.1.25"),
        )
        self.assertIsNone(decode_v2_discovery_offer(payload, "8.8.8.8"))

    def test_local_address_detection_returns_only_private_ipv4_values(self):
        for address in local_ipv4_addresses():
            self.assertTrue(address.count(".") == 3)
            self.assertNotIn(address, {"0.0.0.0", "127.0.0.1"})

    def test_receiver_qr_uses_android_control_port_and_one_session_pin(self):
        payload = create_receiver_qr_payload(
            ["192.168.1.20", "192.168.1.21", "192.168.1.20", "8.8.8.8"],
            "004219837",
        )
        uri = urlsplit(payload)
        query = parse_qs(uri.query)
        self.assertEqual("malekplay", uri.scheme)
        self.assertEqual("ultra-share", uri.netloc)
        self.assertEqual(["2"], query["v"])
        self.assertEqual(["192.168.1.20", "192.168.1.21"], query["host"])
        self.assertEqual(["38744"], query["port"])
        self.assertEqual(["004219837"], query["secret"])

    def test_receiver_qr_rejects_invalid_or_missing_lan_hosts(self):
        with self.assertRaises(ValueError):
            create_receiver_qr_payload(["8.8.8.8"], "004219837")
        with self.assertRaises(ValueError):
            create_receiver_qr_payload(["192.168.1.20"], "123")


if __name__ == "__main__":
    unittest.main()
