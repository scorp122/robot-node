"""Writes reference data for the Java core tests (tests/jvm/com/robotnode/core/CoreTest.java).

Usage: python gen_yolo_fixtures.py MODEL.onnx IMAGE [IMAGE ...] OUT_DIR
Raw model outputs come from ONNX Runtime on images letterboxed by extras/python/pixel_node.py;
detections from pixel_node.py's decoder and (if installed) from Ultralytics itself.
Needs: pip install onnxruntime opencv-python-headless numpy  [ultralytics]
"""
import json
import os
import sys

import cv2
import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "..", "extras", "python"))
import pixel_node  # noqa: E402

model, images, out_dir = sys.argv[1], sys.argv[2:-1], sys.argv[-1]
os.makedirs(out_dir, exist_ok=True)
det = pixel_node.YoloDetector(model, backend="ort", conf=0.25, iou=0.45, max_det=300, threads=2)
cases = []
for path in images:
    img = cv2.imread(path)
    h0, w0 = img.shape[:2]
    lb, r, padx, pady = pixel_node.letterbox(img, det.input_hw)
    blob = cv2.dnn.blobFromImage(lb, scalefactor=1.0 / 255.0, swapRB=True)
    out = det._sess.run(None, {det._in_name: blob})[0].astype(np.float32)
    name = os.path.splitext(os.path.basename(path))[0]
    out.tofile(os.path.join(out_dir, name + ".bin"))
    dets = det._postprocess(out, r, padx, pady, w0, h0)
    case = {"name": name, "dims": list(out.shape), "src": [w0, h0], "dst": [det.input_hw[1], det.input_hw[0]],
            "r": r, "pad": [padx, pady],
            "python": [[d.cls, d.conf] + list(d.box) for d in dets]}
    try:
        from ultralytics import YOLO
        res = YOLO(model, task="detect").predict(path, imgsz=det.input_hw[0], conf=0.25, iou=0.45, max_det=300, verbose=False)[0]
        b = res.boxes
        case["ultralytics"] = [[int(c), float(s)] + [float(v) for v in xyxy]
                               for c, s, xyxy in zip(b.cls.tolist(), b.conf.tolist(), b.xyxy.tolist())]
    except ImportError:
        pass
    cases.append(case)
    print(name, "python dets:", len(case["python"]), "ultralytics:", len(case.get("ultralytics", [])))

# letterbox geometry for awkward sizes, from the Python implementation
geo = []
for w, h, dw, dh in [(1280, 720, 320, 320), (720, 1280, 320, 320), (640, 480, 320, 320), (1920, 1080, 640, 640),
                     (321, 241, 320, 320), (1000, 333, 320, 320), (333, 1000, 320, 320), (1280, 960, 640, 384)]:
    _, r, left, top = pixel_node.letterbox(np.zeros((h, w, 3), np.uint8), (dh, dw))
    lbimg = pixel_node.letterbox(np.zeros((h, w, 3), np.uint8), (dh, dw))[0]
    geo.append({"src": [w, h], "dst": [dw, dh], "r": r, "left": left, "top": top, "shape": list(lbimg.shape[:2])})

meta, shape = pixel_node.read_onnx_info(model)
info = {"imgsz": meta.get("imgsz"), "names": len(det.names), "first_name": det.names[0], "last_name": det.names[-1],
        "shape": [d if d is not None else -1 for d in shape] if shape else None, "end2end": det.end2end}
with open(os.path.join(out_dir, "cases.json"), "w") as f:
    json.dump({"cases": cases, "letterbox": geo, "onnx": info}, f, indent=1)
print("wrote", out_dir)
