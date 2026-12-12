import io
import unittest
from unittest.mock import patch

import bridge


class UploadTest(unittest.TestCase):
    @patch("bridge.threading.Timer")
    def test_partial_upload(self, timer):
        with self.assertRaises(ConnectionError):
            bridge.read_upload(io.BytesIO(b"part"), 10)
        timer.return_value.cancel.assert_called_once()

    @patch("bridge.threading.Timer")
    def test_complete(self, timer):
        self.assertEqual(bridge.read_upload(io.BytesIO(b"abc"), 3), b"abc")
        timer.return_value.start.assert_called_once()
        timer.return_value.cancel.assert_called_once()


if __name__ == "__main__":
    unittest.main()
