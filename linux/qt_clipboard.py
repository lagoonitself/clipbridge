"""Marshal HTTP workers' clipboard requests onto the Qt GUI thread."""

from concurrent.futures import Future

from PySide6.QtCore import QBuffer, QIODevice, QObject, Signal, Slot
from PySide6.QtGui import QGuiApplication, QImage

import bridge
import images


class Clipboard(QObject):
    requested = Signal(object, object)

    def __init__(self):
        super().__init__()
        self.requested.connect(self.execute)
        self.previous = self.encoded = None

    def call(self, data):
        result = Future()
        self.requested.emit(result, data)
        try:
            return result.result(timeout=20)
        except TimeoutError:
            result.cancel()
            raise

    def read(self):
        return self.call(None)

    def write(self, data):
        return self.call(data)

    @Slot(object, object)
    def execute(self, result, data):
        if not result.set_running_or_notify_cancel():
            return
        try:
            cb = QGuiApplication.clipboard()
            if data is None:
                result.set_result(self.snapshot(cb))
            elif data.startswith(images.PNG):
                image = QImage.fromData(data, "PNG")
                if image.isNull():
                    raise ValueError("Invalid picture")
                cb.setImage(image)
                # Native formats can change PNG encoding. Fingerprint the actual clipboard.
                kind, stored = self.snapshot(cb)
                if kind != "image":
                    raise OSError("Clipboard write failed")
                result.set_result(stored)
            else:
                cb.setText(data.decode())
                if cb.text() != data.decode():
                    raise OSError("Clipboard write failed")
                result.set_result(data)
        except Exception as error:
            result.set_exception(OSError(str(error)))

    def snapshot(self, cb):
        mime = cb.mimeData()
        if mime is not None and mime.hasImage():
            image = cb.image()
            if image.isNull() or image.width() * image.height() > images.PIXEL_LIMIT:
                raise ValueError("Unsupported picture")
            # Multiple watchers can poll the same large screenshot every second.
            if self.previous is not None and self.previous == image:
                return "image", self.encoded
            buf = QBuffer()
            buf.open(QIODevice.OpenModeFlag.WriteOnly)
            if not image.save(buf, "PNG") or buf.size() > images.WAYLAND_PNG_LIMIT:
                raise ValueError("Picture too large")
            self.previous, self.encoded = image, bytes(buf.data())
            return "image", self.encoded
        self.previous = self.encoded = None
        data = cb.text().encode()
        if len(data) > bridge.LIMIT:
            raise OverflowError
        return "text", data
