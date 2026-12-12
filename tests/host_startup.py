"""Smoke-test the host lifecycle without using a real tailnet or pairing."""

import os
import sys
import tempfile
from pathlib import Path
from unittest.mock import patch


def main():
    with tempfile.TemporaryDirectory() as tmp:
        # Set both home variables before the shared modules resolve state paths.
        os.environ.update(HOME=tmp, USERPROFILE=tmp)
        sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
        import host

        assert host.devices.STATE.is_relative_to(Path(tmp))

        def pair():
            host.QTimer.singleShot(250, lambda: host.QApplication.instance().closeAllWindows())
            return "127.0.0.1", "127.0.0.1"

        platform = sys.platform if sys.platform != "linux" else "darwin"
        with (
            patch.object(host.sys, "platform", platform),
            patch.object(host, "select_pair", pair),
            patch.object(host.bridge, "PORT", 0),
        ):
            assert host.main() == 0
            assert host.devices.CONFIG.exists()
            assert not host.devices.PAIRING.exists()
    print("Host startup and shutdown passed")


if __name__ == "__main__":
    main()
