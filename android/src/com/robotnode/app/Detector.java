package com.robotnode.app;

import com.robotnode.core.OnnxInfo;
import com.robotnode.core.YoloPost;

import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.dnn.Dnn;
import org.opencv.dnn.Net;
import org.opencv.imgproc.Imgproc;

import java.util.List;

/** YOLO (v8/11/26 ONNX) on the CPU with OpenCV DNN; decoding in YoloPost (tested against Ultralytics). */
final class Detector {
    private final Net net;
    private final int inW;
    private final int inH;
    private final boolean end2end;
    private final String[] names;
    final String backendDesc;
    final String modelName;
    volatile float conf;
    volatile float iou;
    volatile int maxDet;
    private final Mat resized = new Mat();
    private final Mat padded = new Mat();

    Detector(String path, String modelName, OnnxInfo info, int threads, boolean fp16, float conf, float iou, int maxDet) {
        Core.setNumThreads(threads);
        net = Dnn.readNetFromONNX(path);
        if (fp16) {
            net.setPreferableBackend(Dnn.DNN_BACKEND_OPENCV);
            net.setPreferableTarget(Dnn.DNN_TARGET_CPU_FP16);
        }
        int[] hw = info.inputHw();
        inH = hw[0];
        inW = hw[1];
        end2end = info.end2end();
        names = info.names();
        this.modelName = modelName;
        this.conf = conf;
        this.iou = iou;
        this.maxDet = maxDet;
        backendDesc = "OpenCV " + Core.VERSION + " DNN [CPU" + (fp16 ? " FP16" : "") + ", " + threads + " threads]";
    }

    String label(int cls) {
        return cls >= 0 && cls < names.length ? names[cls] : "class" + cls;
    }

    /** Detections in the coordinates of bgr. */
    List<YoloPost.Det> detect(Mat bgr) {
        int w = bgr.cols();
        int h = bgr.rows();
        YoloPost.Letterbox lb = new YoloPost.Letterbox(w, h, inW, inH);
        Mat src = bgr;
        if (lb.newW != w || lb.newH != h) {
            Imgproc.resize(bgr, resized, new Size(lb.newW, lb.newH), 0, 0, Imgproc.INTER_LINEAR);
            src = resized;
        }
        if (lb.top + lb.bottom + lb.left + lb.right > 0) {
            Core.copyMakeBorder(src, padded, lb.top, lb.bottom, lb.left, lb.right, Core.BORDER_CONSTANT, new Scalar(114, 114, 114));
            src = padded;
        }
        Mat blob = Dnn.blobFromImage(src, 1.0 / 255.0, new Size(), new Scalar(0, 0, 0), true, false, CvType.CV_32F);
        net.setInput(blob);
        Mat out = net.forward();
        int[] dims = new int[out.dims()];
        int total = 1;
        for (int i = 0; i < dims.length; i++) {
            dims[i] = out.size(i);
            total *= dims[i];
        }
        float[] data = new float[total];
        Mat flat = out.reshape(1, 1);
        flat.get(0, 0, data);
        flat.release();
        out.release();
        blob.release();
        return YoloPost.decode(data, dims, end2end, conf, iou, maxDet, null, lb, w, h);
    }

    void release() {
        resized.release();
        padded.release();
    }
}
