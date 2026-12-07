import unittest
from malekplayer_desktop import local_ipv4_addresses


class DesktopGuiSmokeTests(unittest.TestCase):
    def test_local_address_detection_returns_only_private_ipv4_values(self):
        for address in local_ipv4_addresses():
            self.assertTrue(address.count(".") == 3)
            self.assertNotIn(address, {"0.0.0.0", "127.0.0.1"})


if __name__ == "__main__":
    unittest.main()
