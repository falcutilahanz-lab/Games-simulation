package com.example.lasertag;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.util.Map;

/**
 * Hosts the live camera preview and the Canvas game overlay.
 * Handles immersive fullscreen and runtime CAMERA / VIBRATE permissions with a retry UI.
 */
public class MainActivity extends AppCompatActivity {

    private PreviewView previewView;
    private LaserGameView gameView;
    private View permissionPanel;
    private TextView permBody;
    private Button btnRetry;
    private Button btnSettings;

    private boolean cameraAttached = false;
    private boolean askedOnce = false;

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
                    this::onPermissionResult);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_main);

        previewView = findViewById(R.id.previewView);
        previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        gameView = findViewById(R.id.gameView);
        permissionPanel = findViewById(R.id.permissionPanel);
        permBody = findViewById(R.id.permBody);
        btnRetry = findViewById(R.id.btnRetry);
        btnSettings = findViewById(R.id.btnSettings);

        btnRetry.setOnClickListener(v -> requestPermissions());
        btnSettings.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        });

        enterImmersive();
        if (hasCamera()) {
            startGame();
        } else {
            requestPermissions();
        }
    }

    private boolean hasCamera() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPermissions() {
        askedOnce = true;
        permissionLauncher.launch(new String[]{Manifest.permission.CAMERA, Manifest.permission.VIBRATE});
    }

    private void onPermissionResult(Map<String, Boolean> result) {
        // VIBRATE is a normal (install-time) permission; it is optional for gameplay anyway.
        if (hasCamera()) {
            startGame();
        } else {
            showPermissionDenied();
        }
    }

    private void showPermissionDenied() {
        gameView.setVisibility(View.GONE);
        permissionPanel.setVisibility(View.VISIBLE);
        boolean canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                this, Manifest.permission.CAMERA);
        if (canAskAgain || !askedOnce) {
            permBody.setText(R.string.perm_denied_body);
            btnRetry.setVisibility(View.VISIBLE);
            btnSettings.setVisibility(View.GONE);
        } else {
            permBody.setText(R.string.perm_blocked_body);
            btnRetry.setVisibility(View.VISIBLE);
            btnSettings.setVisibility(View.VISIBLE);
        }
    }

    private void startGame() {
        permissionPanel.setVisibility(View.GONE);
        gameView.setVisibility(View.VISIBLE);
        if (!cameraAttached) {
            cameraAttached = true;
            gameView.attachCamera(this, previewView);
        }
    }

    private void enterImmersive() {
        WindowInsetsControllerCompat c =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (c != null) {
            c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsetsCompat.Type.systemBars());
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enterImmersive();
    }

    @Override
    protected void onResume() {
        super.onResume();
        enterImmersive();
        if (hasCamera()) {
            if (permissionPanel.getVisibility() == View.VISIBLE) startGame();
        }
        gameView.onHostResume();
    }

    @Override
    protected void onPause() {
        gameView.onHostPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        gameView.onHostDestroy();
        super.onDestroy();
    }
}
