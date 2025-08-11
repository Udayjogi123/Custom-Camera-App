package com.example.customcameraapp;

import android.Manifest;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.provider.MediaStore;
import android.util.Rational;
import android.util.Size;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.OptIn;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraControl;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.MeteringPointFactory;
import androidx.camera.core.Preview;
import androidx.camera.core.TorchState;
import androidx.camera.core.VideoCapture;
import androidx.camera.core.VideoCaptureException;
import androidx.camera.core.VideoRecordEvent;
import androidx.camera.core.impl.utils.executor.CameraXExecutors;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.video.MediaStoreOutputOptions;
import androidx.camera.video.Recorder;
import androidx.camera.video.Recording;
import androidx.camera.video.VideoCapture;
import androidx.camera.video.VideoRecordEvent;
import androidx.camera.video.VideoRecordEvent.Finalize;
import androidx.camera.video.VideoRecordEvent.Status;
import androidx.camera.video.VideoRecordEvent.Start;
import androidx.camera.video.VideoSpec;
import androidx.camera.video.QualitySelector;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutionException;

public class MainActivity extends AppCompatActivity {

    private final String[] REQUIRED_PERMISSIONS = new String[]{
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
    };
    private final int REQUEST_CODE_PERMISSIONS = 10;

    private PreviewView previewView;
    private ImageButton btnSwitchCamera, btnFlash, btnRecord, btnGallery, btnGrid, btnTimerBtn;
    private ImageView thumbnail, gridOverlay;
    private SeekBar seekZoom, seekExposure;
    private Spinner spinnerAspect;
    private TextView tvTimer;

    private ProcessCameraProvider cameraProvider;
    private Camera camera;
    private CameraSelector cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA;

    private Preview preview;
    private ImageCapture imageCapture;
    private androidx.camera.video.VideoCapture<Recorder> videoCapture;
    private Recorder recorder;
    private Recording activeRecording;

    private boolean isRecording = false;
    private int flashMode = ImageCapture.FLASH_MODE_OFF; // 0=OFF, 1=ON, 2=AUTO (we map)
    private int timerSeconds = 0;
    private boolean gridVisible = false;

    private ScaleGestureDetector scaleGestureDetector;
    private float currentZoomRatio = 1f;

    private Handler handler = new Handler();

    // Permission launcher (modern)
    private ActivityResultLauncher<String[]> permissionLauncher;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // Find views
        previewView = findViewById(R.id.previewView);
        btnSwitchCamera = findViewById(R.id.btnSwitchCamera);
        btnFlash = findViewById(R.id.btnFlash);
        btnRecord = findViewById(R.id.btnRecord);
        btnGallery = findViewById(R.id.btnGallery);
        btnGrid = findViewById(R.id.btnGrid);
        thumbnail = findViewById(R.id.thumbnail);
        gridOverlay = findViewById(R.id.gridOverlay);
        seekZoom = findViewById(R.id.seekZoom);
        seekExposure = findViewById(R.id.seekExposure);
        spinnerAspect = findViewById(R.id.spinnerAspect);
        tvTimer = findViewById(R.id.tvTimer);
        btnTimerBtn = findViewById(R.id.btnTimer);

        // Permission launcher
        permissionLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                result -> {
                    boolean allGranted = true;
                    for (Boolean granted : result.values()) if (!granted) allGranted = false;
                    if (allGranted) startCamera();
                    else {
                        Toast.makeText(this, "Permissions required", Toast.LENGTH_SHORT).show();
                        finish();
                    }
                }
        );

        if (!allPermissionsGranted()) {
            permissionLauncher.launch(REQUIRED_PERMISSIONS);
        } else {
            startCamera();
        }

        btnSwitchCamera.setOnClickListener(v -> {
            toggleCamera();
        });

        btnFlash.setOnClickListener(v -> cycleFlashMode());

        btnGrid.setOnClickListener(v -> {
            gridVisible = !gridVisible;
            gridOverlay.setVisibility(gridVisible ? View.VISIBLE : View.GONE);
        });

        ArrayAdapter<CharSequence> adapter = ArrayAdapter.createFromResource(this,
                R.array.aspect_ratios, android.R.layout.simple_spinner_item);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinnerAspect.setAdapter(adapter);
        spinnerAspect.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                // Restart camera with new aspect ratio
                startCamera();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        btnRecord.setOnClickListener(v -> {
            if (!isRecording) startRecording();
            else stopRecording();
        });

        btnGallery.setOnClickListener(v -> openGallery());

        btnTimerBtn.setOnClickListener(v -> {
            // cycle timer: Off -> 2 -> 5 -> 10 -> Off
            if (timerSeconds == 0) timerSeconds = 2;
            else if (timerSeconds == 2) timerSeconds = 5;
            else if (timerSeconds == 5) timerSeconds = 10;
            else timerSeconds = 0;
            tvTimer.setText(timerSeconds == 0 ? "Off" : timerSeconds + "s");
        });

        previewView.setOnTouchListener((v, event) -> {
            // handle tap to focus & pinch to zoom gestures
            handleTouch(event);
            return true;
        });

        // Zoom SeekBar
        seekZoom.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (camera != null) {
                    float max = camera.getCameraInfo().getZoomState().getValue().getMaxZoomRatio();
                    float min = camera.getCameraInfo().getZoomState().getValue().getMinZoomRatio();
                    float ratio = min + (progress / 100f) * (max - min);
                    camera.getCameraControl().setZoomRatio(ratio);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        // Exposure SeekBar (map exposureCompensationRange)
        seekExposure.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (camera != null) {
                    CameraInfo info = camera.getCameraInfo();
                    // Safety: query range and map
                    try {
                        androidx.camera.core.CameraInfo.CameraInfoZoomState zoomState = null;
                    } catch (Exception ignored) {}
                    // NOTE: Exposure implementation depends on Camera2 support; for simple apps skip exact mapping here.
                }
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });

        // Thumbnail click to open last saved item
        thumbnail.setOnClickListener(v -> openGallery());
    }

    private boolean allPermissionsGranted() {
        for (String p : REQUIRED_PERMISSIONS) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED)
                return false;
        }
        return true;
    }

    private void toggleCamera() {
        if (cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA) {
            cameraSelector = CameraSelector.DEFAULT_FRONT_CAMERA;
        } else {
            cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA;
        }
        startCamera();
    }

    private void cycleFlashMode() {
        // Cycle: OFF -> ON (TORCH) -> AUTO -> OFF
        if (flashMode == ImageCapture.FLASH_MODE_OFF) {
            flashMode = ImageCapture.FLASH_MODE_ON;
            btnFlash.setImageResource(R.drawable.ic_flash_on);
            enableTorch(false);
        } else if (flashMode == ImageCapture.FLASH_MODE_ON) {
            flashMode = ImageCapture.FLASH_MODE_AUTO;
            btnFlash.setImageResource(R.drawable.ic_flash_auto);
            enableTorch(false);
        } else {
            flashMode = ImageCapture.FLASH_MODE_OFF;
            btnFlash.setImageResource(R.drawable.ic_flash_off);
            enableTorch(false);
        }
        if (imageCapture != null) imageCapture.setFlashMode(flashMode);
    }

    private void enableTorch(boolean on) {
        if (camera != null) camera.getCameraControl().enableTorch(on);
    }

    private void startCamera() {
        ListenableFuture<ProcessCameraProvider> cameraProviderFuture = ProcessCameraProvider.getInstance(this);
        cameraProviderFuture.addListener(() -> {
            try {
                cameraProvider = cameraProviderFuture.get();
                bindCameraUseCases();
            } catch (ExecutionException | InterruptedException e) {
                e.printStackTrace();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void bindCameraUseCases() {
        if (cameraProvider == null) return;

        cameraProvider.unbindAll();

        // Aspect ratio from spinner selection
        String sel = (String) spinnerAspect.getSelectedItem();
        int aspect = AspectRatio.RATIO_4_3;
        if (sel != null) {
            if (sel.equals("16:9")) aspect = AspectRatio.RATIO_16_9;
            else if (sel.equals("1:1")) aspect = AspectRatio.RATIO_4_3; // CameraX doesn't have 1:1 constant; keep 4:3 and crop in UI if needed
        }

        Preview.Builder previewBuilder = new Preview.Builder()
                .setTargetAspectRatio(aspect);

        preview = previewBuilder.build();
        preview.setSurfaceProvider(previewView.getSurfaceProvider());

        imageCapture = new ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setTargetAspectRatio(aspect)
                .build();

        // Video: using Recorder & VideoCapture (CameraX Video API)
        recorder = new Recorder.Builder()
                .setQualitySelector(QualitySelector.from(QualitySelector.FALLBACK_STRATEGY_NONE, androidx.camera.video.Quality.HIGHEST))
                .build();
        videoCapture = androidx.camera.video.VideoCapture.withOutput(recorder);

        try {
            camera = cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageCapture, videoCapture);
        } catch (Exception e) {
            e.printStackTrace();
            Toast.makeText(this, "Binding failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }

        // Set initial flash mode on ImageCapture
        imageCapture.setFlashMode(flashMode);
    }

    // --- Photo capture ---
    public void capturePhoto(View view) {
        takePhoto();
    }

    private void takePhoto() {
        if (imageCapture == null) return;

        Runnable captureRunnable = () -> {
            String filename = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date()) + ".jpg";
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, filename);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/CustomCamera");
            }

            ImageCapture.OutputFileOptions outputOptions =
                    new ImageCapture.OutputFileOptions.Builder(
                            getContentResolver(),
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            values
                    ).build();

            imageCapture.takePicture(outputOptions, ContextCompat.getMainExecutor(this),
                    new ImageCapture.OnImageSavedCallback() {
                        @Override
                        public void onImageSaved(@NonNull ImageCapture.OutputFileResults outputFileResults) {
                            Uri savedUri = outputFileResults.getSavedUri();
                            runOnUiThread(() -> {
                                Toast.makeText(MainActivity.this, "Photo saved", Toast.LENGTH_SHORT).show();
                                if (savedUri != null) thumbnail.setImageURI(savedUri);
                            });
                        }

                        @Override
                        public void onError(@NonNull ImageCaptureException exception) {
                            runOnUiThread(() -> Toast.makeText(MainActivity.this, "Photo error: " + exception.getMessage(), Toast.LENGTH_SHORT).show());
                        }
                    });
        };

        if (timerSeconds > 0) {
            Toast.makeText(this, "Timer: " + timerSeconds + "s", Toast.LENGTH_SHORT).show();
            handler.postDelayed(captureRunnable, timerSeconds * 1000L);
        } else {
            captureRunnable.run();
        }
    }

    // --- Video recording ---
    private void startRecording() {
        if (videoCapture == null) {
            Toast.makeText(this, "Video not ready", Toast.LENGTH_SHORT).show();
            return;
        }

        String filename = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(new Date()) + ".mp4";
        ContentValues contentValues = new ContentValues();
        contentValues.put(MediaStore.Video.Media.DISPLAY_NAME, filename);
        contentValues.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            contentValues.put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/CustomCamera");
        }

        MediaStoreOutputOptions outputOptions =
                new MediaStoreOutputOptions.Builder(getContentResolver(), MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
                        .setContentValues(contentValues).build();

        activeRecording = videoCapture.getOutput().prepareRecording(this, outputOptions);
        // Request permission for audio if needed
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            activeRecording.withAudioEnabled();
        }
        activeRecording.start(ContextCompat.getMainExecutor(this), recordEvent -> {
            if (recordEvent instanceof VideoRecordEvent.Start) {
                isRecording = true;
                runOnUiThread(() -> {
                    Toast.makeText(this, "Recording started", Toast.LENGTH_SHORT).show();
                    btnRecord.setImageResource(R.drawable.ic_stop);
                });
            } else if (recordEvent instanceof VideoRecordEvent.Finalize) {
                isRecording = false;
                VideoRecordEvent.Finalize finalize = (VideoRecordEvent.Finalize) recordEvent;
                Uri savedUri = finalize.getOutputResults().getOutputUri();
                runOnUiThread(() -> {
                    Toast.makeText(this, "Recording saved", Toast.LENGTH_SHORT).show();
                    if (savedUri != null) thumbnail.setImageURI(savedUri);
                    btnRecord.setImageResource(R.drawable.ic_camera);
                });
            } else if (recordEvent instanceof VideoRecordEvent.Status) {
                // progress updates can be handled here
            }
        });
    }

    private void stopRecording() {
        if (activeRecording != null) {
            activeRecording.stop();
            activeRecording = null;
        }
    }

    private void openGallery() {
        Intent intent = new Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
        startActivity(intent);
    }

    // --- Touch to focus & pinch zoom ---
    private GestureDetector gestureDetector;
    private ScaleGestureDetector scaleDetector;

    private void handleTouch(MotionEvent event) {
        if (gestureDetector == null) {
            gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onSingleTapUp(MotionEvent e) {
                    performTapToFocus(e.getX(), e.getY());
                    return true;
                }
            });
        }
        if (scaleDetector == null) {
            scaleDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector detector) {
                    if (camera != null) {
                        float current = camera.getCameraInfo().getZoomState().getValue().getZoomRatio();
                        float delta = detector.getScaleFactor();
                        camera.getCameraControl().setZoomRatio(current * delta);
                    }
                    return true;
                }
            });
        }

        gestureDetector.onTouchEvent(event);
        scaleDetector.onTouchEvent(event);
    }

    private void performTapToFocus(float x, float y) {
        if (camera == null) return;
        MeteringPointFactory factory = preview.getMeteringPointFactory();
        androidx.camera.core.MeteringPoint point = factory.createPoint(x, y);
        FocusMeteringAction action = new FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                .addPoint(point, FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS)
                .build();
        camera.getCameraControl().startFocusAndMetering(action);
    }

    // --- lifecycle ---
    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (cameraProvider != null) cameraProvider.unbindAll();
    }
}
