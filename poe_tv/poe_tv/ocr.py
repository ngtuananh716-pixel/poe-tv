"""Bọc engine OCR (RapidOCR chạy bằng ONNX, không cần mạng)."""
from __future__ import annotations

import copy
import os
from dataclasses import dataclass

import cv2
import numpy as np

_ENGINE = None
_LIGHT = None


def threads() -> int:
    """Số luồng CPU cho OCR: mặc định một nửa số luồng máy, tối đa 4 (đỡ nóng máy, nhất là MacBook).
    Đặt biến môi trường POE_TV_THREADS để đổi."""
    raw = os.environ.get("POE_TV_THREADS", "")
    if raw.isdigit() and int(raw) > 0:
        return int(raw)
    return max(1, min(4, (os.cpu_count() or 4) // 2))


def engine():
    global _ENGINE
    if _ENGINE is None:
        # RapidOCR 1.2.3 không cho chỉnh số luồng: thay SessionOptions trước khi nó tạo phiên ONNX.
        import rapidocr_onnxruntime.utils as rutils
        base = rutils.SessionOptions

        def limited():
            opt = base()
            opt.intra_op_num_threads = threads()
            opt.inter_op_num_threads = 1
            return opt

        rutils.SessionOptions = limited
        from rapidocr_onnxruntime import RapidOCR
        _ENGINE = RapidOCR()
    return _ENGINE


def light_detector():
    """Bộ tìm chữ không phóng to ảnh (dùng chung phiên ONNX với bộ thường). Bộ thường luôn phóng cạnh ngắn lên 736 điểm
    ảnh, nên một dải ngang như dòng gợi ý nút ở đáy màn hình bị phóng gấp hơn 3 lần, tốn gấp chục lần CPU
    (27/12/2026 đo dải đáy khung 1080p: 1.270 ms → 100 ms CPU)."""
    global _LIGHT
    if _LIGHT is None:
        det = engine().text_detector
        light = copy.copy(det)
        light.preprocess_op = list(det.preprocess_op)
        resize = copy.copy(det.preprocess_op[0])         # DetResizeForTest
        resize.limit_type, resize.limit_side_len = "max", 1280
        light.preprocess_op[0] = resize
        _LIGHT = light
    return _LIGHT


@dataclass
class Line:
    text: str
    x0: float
    y0: float
    x1: float
    y1: float
    conf: float

    @property
    def cx(self):
        return (self.x0 + self.x1) / 2

    @property
    def cy(self):
        return (self.y0 + self.y1) / 2

    @property
    def h(self):
        return self.y1 - self.y0


def read(img: np.ndarray, scale: float = 1.0) -> list[Line]:
    """OCR một ảnh; trả về các dòng với tọa độ theo ảnh gốc."""
    src = img if scale == 1.0 else cv2.resize(img, None, fx=scale, fy=scale, interpolation=cv2.INTER_CUBIC)
    res, _ = engine()(src)
    out = []
    for box, text, conf in res or []:
        xs = [p[0] / scale for p in box]
        ys = [p[1] / scale for p in box]
        out.append(Line(text.strip(), min(xs), min(ys), max(xs), max(ys), float(conf)))
    out.sort(key=lambda l: (l.y0, l.x0))
    return out


def read_fast(img: np.ndarray, det_max: int = 1280, light: bool = False) -> list[Line]:
    """Tìm vị trí chữ trên ảnh thu nhỏ (cạnh dài ≤ det_max, nhanh hơn), rồi đọc chữ trên các ô cắt từ ảnh GỐC
    (không mất nét như đọc trên ảnh thu nhỏ). Bỏ bước xoay chữ vì chữ trong game luôn nằm ngang.
    light: dải ảnh hẹp, tìm chữ không phóng to (light_detector)."""
    e = engine()
    H, W = img.shape[:2]
    s = min(1.0, det_max / max(H, W))
    small = img if s == 1.0 else cv2.resize(img, None, fx=s, fy=s, interpolation=cv2.INTER_AREA)
    boxes, _ = (light_detector() if light else e.text_detector)(small)
    if boxes is None or len(boxes) == 0:
        return []
    boxes = e.sorted_boxes(boxes)
    full = [np.array(b, dtype=np.float32) / s for b in boxes]
    crops = e.get_crop_img_list(img, full)
    rec, _ = e.text_recognizer(crops)
    out = []
    for b, (text, conf) in zip(full, rec):
        if float(conf) < e.text_score or not text.strip():
            continue
        xs, ys = b[:, 0], b[:, 1]
        out.append(Line(text.strip(), float(xs.min()), float(ys.min()), float(xs.max()), float(ys.max()), float(conf)))
    out.sort(key=lambda l: (l.y0, l.x0))
    return out
