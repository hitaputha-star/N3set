OPTIONAL: YOLO11n detector.
Put the file  yolo11n.tflite  in this folder (native/voc/assets/). The build copies it into the app.
If it is missing the app uses the built-in EfficientDet model instead.

How to make the file (free, ~3 minutes, Google Colab):
  !pip -q install ultralytics
  !yolo export model=yolo11n.pt format=tflite imgsz=640
  Download  yolo11n_saved_model/yolo11n_float32.tflite  (or _float16.tflite) and rename it  yolo11n.tflite
(Note: YOLO11 is AGPL-3.0 licensed - fine for personal use.)
