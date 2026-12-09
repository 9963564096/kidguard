package com.kidguard.app.service;

import android.content.Context;
import android.content.Intent;

import androidx.core.content.ContextCompat;

import java.util.Map;

public final class NativeStreamBridge {
    private NativeStreamBridge() {}

    public static boolean startCameraService(Context context, Map<?, ?> args) {
        if (context == null || args == null) return false;
        Intent intent = new Intent(context.getApplicationContext(), CameraForegroundService.class);
        intent.setAction(CameraForegroundService.ACTION_START);
        intent.putExtra(CameraForegroundService.EXTRA_MODE, "camera");
        putCommonExtras(intent, args);
        Object facing = args.get("cameraFacing");
        intent.putExtra(
                CameraForegroundService.EXTRA_CAMERA_FACING,
                facing != null ? String.valueOf(facing) : "back"
        );
        ContextCompat.startForegroundService(context.getApplicationContext(), intent);
        return true;
    }

    public static boolean stopCameraService(Context context) {
        if (context == null) return false;
        Intent intent = new Intent(context.getApplicationContext(), CameraForegroundService.class);
        intent.setAction(CameraForegroundService.ACTION_STOP);
        intent.putExtra(CameraForegroundService.EXTRA_MODE, "camera");
        ContextCompat.startForegroundService(context.getApplicationContext(), intent);
        return true;
    }

    public static boolean switchCamera(Context context, Map<?, ?> args) {
        if (context == null || args == null) return false;
        Intent intent = new Intent(context.getApplicationContext(), CameraForegroundService.class);
        intent.setAction(CameraForegroundService.ACTION_SWITCH_CAMERA);
        intent.putExtra(CameraForegroundService.EXTRA_MODE, "camera");
        putIfPresent(intent, CameraForegroundService.EXTRA_DEVICE_ID, args.get("deviceId"));
        putIfPresent(intent, CameraForegroundService.EXTRA_CAMERA_FACING, args.get("cameraFacing"));
        putIfPresent(intent, "commandId", args.get("commandId"));
        ContextCompat.startForegroundService(context.getApplicationContext(), intent);
        return true;
    }

    public static boolean startAudioService(Context context, Map<?, ?> args) {
        if (context == null || args == null) return false;
        Intent intent = new Intent(context.getApplicationContext(), AudioForegroundService.class);
        intent.setAction(CameraForegroundService.ACTION_START);
        intent.putExtra(CameraForegroundService.EXTRA_MODE, "audio");
        putCommonExtras(intent, args);
        ContextCompat.startForegroundService(context.getApplicationContext(), intent);
        return true;
    }

    public static boolean stopAudioService(Context context) {
        if (context == null) return false;
        Intent intent = new Intent(context.getApplicationContext(), AudioForegroundService.class);
        intent.setAction(CameraForegroundService.ACTION_STOP);
        intent.putExtra(CameraForegroundService.EXTRA_MODE, "audio");
        ContextCompat.startForegroundService(context.getApplicationContext(), intent);
        return true;
    }

    private static void putCommonExtras(Intent intent, Map<?, ?> args) {
        putIfPresent(intent, CameraForegroundService.EXTRA_DEVICE_ID, args.get("deviceId"));
        putIfPresent(intent, CameraForegroundService.EXTRA_UID, args.get("uid"));
        putIfPresent(intent, CameraForegroundService.EXTRA_PARENT_UID, args.get("parentUid"));
        putIfPresent(intent, CameraForegroundService.EXTRA_API_KEY, args.get("apiKey"));
        putIfPresent(intent, CameraForegroundService.EXTRA_DATABASE_URL, args.get("databaseURL"));
        putIfPresent(intent, CameraForegroundService.EXTRA_REFRESH_TOKEN, args.get("refreshToken"));
        putIfPresent(intent, CameraForegroundService.EXTRA_ICE_SERVERS, args.get("iceServers"));
        Object hasAudioPermission = args.get(CameraForegroundService.EXTRA_HAS_AUDIO_PERMISSION);
        if (hasAudioPermission instanceof Boolean) {
            intent.putExtra(
                    CameraForegroundService.EXTRA_HAS_AUDIO_PERMISSION,
                    (Boolean) hasAudioPermission
            );
        }
    }

    private static void putIfPresent(Intent intent, String key, Object value) {
        if (value != null) {
            intent.putExtra(key, String.valueOf(value));
        }
    }
}
