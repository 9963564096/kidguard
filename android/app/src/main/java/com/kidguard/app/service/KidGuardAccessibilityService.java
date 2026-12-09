package com.kidguard.app.service;

import android.accessibilityservice.AccessibilityService;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class KidGuardAccessibilityService extends AccessibilityService {

    private static final String TAG = "KidGuardA11y";
    private static final long THROTTLE_MS = 2000L;
    private static final int MAX_TEXT_LEN = 300;
    private static final int MAX_NODES = 120;

    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private long lastPushTimeMs = 0L;
    private String lastSignature = "";
    private String cachedDeviceId = "";
    private String cachedParentUid = "";

    private static final class PairingInfo {
        final String deviceId;
        final String parentUid;

        PairingInfo(String deviceId, String parentUid) {
            this.deviceId = deviceId;
            this.parentUid = parentUid;
        }
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        readPairingInfo();
        pushStatus(true, "connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getPackageName() == null) {
            return;
        }

        String pkgName = event.getPackageName().toString().trim();
        if (pkgName.isEmpty() || pkgName.equals(getPackageName())) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastPushTimeMs < THROTTLE_MS) {
            return;
        }

        AccessibilityNodeInfo rootNode;
        try {
            rootNode = getRootInActiveWindow();
        } catch (Exception e) {
            rootNode = null;
        }
        if (rootNode == null) {
            return;
        }

        String textSummary = extractScreenText(rootNode);
        String signature = pkgName + "::" + textSummary;
        if (signature.equals(lastSignature)) {
            return;
        }

        PairingInfo pairing = readPairingInfo();
        if (pairing.deviceId.isEmpty()) {
            return;
        }

        lastPushTimeMs = now;
        lastSignature = signature;

        int eventType = event.getEventType();
        pushEvent(pairing, pkgName, eventType, textSummary, now);
    }

    private String extractScreenText(AccessibilityNodeInfo root) {
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new HashSet<>();

        try {
            appendCleanText(root, sb, seen);
            walkChildren(root, sb, seen, new int[]{1});
            return sb.toString();
        } finally {
            safeRecycle(root);
        }
    }

    private void appendCleanText(AccessibilityNodeInfo node, StringBuilder sb, Set<String> seen) {
        if (node == null) {
            return;
        }
        int remaining = MAX_TEXT_LEN - sb.length();
        if (remaining <= 0) {
            return;
        }

        CharSequence rawSeq = node.getText();
        if (rawSeq == null) {
            return;
        }

        String raw = rawSeq.toString().trim().replaceAll("\\s+", " ");
        if (!raw.isEmpty() && seen.add(raw)) {
            String sep = sb.length() > 0 ? " | " : "";
            int allowed = remaining - sep.length();
            if (allowed > 0) {
                int endIdx = Math.min(raw.length(), allowed);
                sb.append(sep).append(raw, 0, endIdx);
            }
        }
    }

    private void walkChildren(
            AccessibilityNodeInfo parent,
            StringBuilder sb,
            Set<String> seen,
            int[] visited
    ) {
        if (parent == null) {
            return;
        }

        int childCount = parent.getChildCount();
        for (int i = 0; i < childCount; i++) {
            if (sb.length() >= MAX_TEXT_LEN || visited[0] >= MAX_NODES) {
                break;
            }

            AccessibilityNodeInfo child;
            try {
                child = parent.getChild(i);
            } catch (Exception e) {
                child = null;
            }
            if (child == null) {
                continue;
            }

            visited[0]++;
            try {
                appendCleanText(child, sb, seen);
                if (sb.length() < MAX_TEXT_LEN && visited[0] < MAX_NODES) {
                    walkChildren(child, sb, seen, visited);
                }
            } finally {
                safeRecycle(child);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void safeRecycle(AccessibilityNodeInfo node) {
        if (node == null) {
            return;
        }
        try {
            node.recycle();
        } catch (Exception ignored) {
        }
    }

    private void pushEvent(
            PairingInfo pairing,
            String pkg,
            int type,
            String text,
            long ts
    ) {
        if (ioExecutor.isShutdown()) {
            return;
        }

        ioExecutor.execute(() -> {
            Map<String, Object> payload = new HashMap<>();
            payload.put("deviceId", pairing.deviceId);
            payload.put("packageName", pkg);
            payload.put("eventType", type);
            payload.put("textSummary", text);
            payload.put("timestamp", ts);
            payload.put("active", true);
            if (!pairing.parentUid.isEmpty()) {
                payload.put("parentUid", pairing.parentUid);
            }

            DatabaseReference ref = FirebaseDatabase.getInstance()
                    .getReference("devices")
                    .child(pairing.deviceId)
                    .child("accessibility_latest");

            ref.setValue(payload)
                    .addOnFailureListener(e -> Log.e(TAG, "Failed to push accessibility event", e));
        });
    }

    private void pushStatus(boolean active, String state) {
        PairingInfo pairing = readPairingInfo();
        if (pairing.deviceId.isEmpty() || ioExecutor.isShutdown()) {
            return;
        }

        ioExecutor.execute(() -> {
            Map<String, Object> status = new HashMap<>();
            status.put("deviceId", pairing.deviceId);
            status.put("active", active);
            status.put("state", state);
            status.put("updatedAt", System.currentTimeMillis());
            if (!pairing.parentUid.isEmpty()) {
                status.put("parentUid", pairing.parentUid);
            }

            DatabaseReference statusRef = FirebaseDatabase.getInstance()
                    .getReference("devices")
                    .child(pairing.deviceId)
                    .child("accessibility_status");

            statusRef.setValue(status)
                    .addOnFailureListener(e -> Log.e(TAG, "Failed to push accessibility status", e));
        });
    }

    private PairingInfo readPairingInfo() {
        SharedPreferences prefs = getSharedPreferences("kidguard_prefs", MODE_PRIVATE);
        SharedPreferences altPrefs = getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE);

        String devId = firstNonBlank(
                prefs.getString("device_id", null),
                altPrefs.getString("flutter.device_id", null),
                cachedDeviceId
        ).trim();

        String pUid = firstNonBlank(
                prefs.getString("parent_uid", null),
                altPrefs.getString("flutter.parent_uid", null),
                cachedParentUid
        ).trim();

        cachedDeviceId = devId;
        cachedParentUid = pUid;
        return new PairingInfo(cachedDeviceId, cachedParentUid);
    }

    private String firstNonBlank(String a, String b, String fallback) {
        if (a != null && !a.trim().isEmpty()) {
            return a;
        }
        if (b != null && !b.trim().isEmpty()) {
            return b;
        }
        return fallback != null ? fallback : "";
    }

    @Override
    public void onInterrupt() {
        pushStatus(false, "interrupted");
    }

    @Override
    public void onDestroy() {
        pushStatus(false, "destroyed");
        ioExecutor.shutdown();
        super.onDestroy();
    }
}
