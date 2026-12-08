package com.kidguard.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.util.Base64;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import com.kidguard.app.MainActivity;
import com.kidguard.app.R;
import org.json.JSONArray;
import org.json.JSONObject;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.Camera2Enumerator;
import org.webrtc.CameraEnumerator;
import org.webrtc.CameraVideoCapturer;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpParameters;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.ScreenCapturerAndroid;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public class CameraForegroundService extends Service {
    public static final String ACTION_START = "com.kidguard.app.camera_service.START";
    public static final String ACTION_RESTORE = "com.kidguard.app.camera_service.RESTORE";
    public static final String ACTION_STOP = "com.kidguard.app.camera_service.STOP";
    public static final String ACTION_SWITCH_CAMERA = "com.kidguard.app.camera_service.SWITCH_CAMERA";
    public static final String ACTION_EVENT = "com.kidguard.app.camera_service.EVENT";
    public static final String EXTRA_STATUS = "status";
    public static final String EXTRA_CODE = "pairingCode";
    public static final String EXTRA_UID = "uid";
    public static final String EXTRA_PARENT_UID = "parentUid";
    public static final String EXTRA_API_KEY = "apiKey";
    public static final String EXTRA_DATABASE_URL = "databaseURL";
    public static final String EXTRA_REFRESH_TOKEN = "refreshToken";
    public static final String EXTRA_ICE_SERVERS = "iceServers";
    public static final String EXTRA_CAMERA_FACING = "cameraFacing";
    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";

    private static final String TAG = "KidGuardCameraService";
    private static final String CHANNEL_ID = "active_stream";
    private static final int CAMERA_NOTIFICATION_ID = 4103;
    private static final int AUDIO_NOTIFICATION_ID = 4104;
    private static final int SCREEN_NOTIFICATION_ID = 4105;
    private static final long SIGNAL_POLL_MS = 1200;
    private static final String RESTART_PREFS = "native_camera_service";
    private static final String CAMERA_RESTART_CONFIG_KEY = "encrypted_config";
    private static final String AUDIO_RESTART_CONFIG_KEY = "encrypted_audio_config";
    private static final String RESTART_KEY_ALIAS = "native_camera_service_config";
    private static boolean peerConnectionFactoryInitialized;
    private static final ConcurrentHashMap<String, String> ACTIVE_STREAMS = new ConcurrentHashMap<>();

    private final ExecutorService signalingExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> receivedCandidates = new HashSet<>();
    private final AtomicLong candidateSequence = new AtomicLong();
    private String code;
    private String mode;
    private String cameraFacing;
    private String uid;
    private String parentUid;
    private volatile String lastCommandId = "";
    private volatile boolean stopped;
    private volatile boolean starting;
    private volatile boolean remoteDescriptionSet;
    private volatile long lastStreamStatusUpdateAt;
    private FirebaseRtdbRestClient database;
    private PeerConnectionFactory factory;
    private volatile PeerConnection peerConnection;
    private EglBase eglBase;
    private SurfaceTextureHelper textureHelper;
    private volatile VideoCapturer capturer;
    private VideoSource videoSource;
    private AudioSource audioSource;
    private VideoTrack videoTrack;
    private AudioTrack audioTrack;
    private MediaProjection.Callback projectionCallback;
    private Runnable signalingPoll;

    public static boolean isStreamingFor(String streamMode, String pairingCode) {
        return pairingCode != null && pairingCode.equals(ACTIVE_STREAMS.get(streamMode));
    }

    public static boolean restartSavedStream(Context context, String streamMode) {
        if (context == null || (!"camera".equals(streamMode) && !"audio".equals(streamMode))) return true;
        if (!HeartbeatForegroundService.isRecoveryEnabled(context) || ACTIVE_STREAMS.containsKey(streamMode)) {
            return true;
        }
        String key = restartConfigKey(streamMode);
        String encryptedConfig = context.getSharedPreferences(RESTART_PREFS, MODE_PRIVATE)
                .getString(key, null);
        if (encryptedConfig == null) return true;

        Class<? extends CameraForegroundService> serviceClass =
                "audio".equals(streamMode) ? AudioForegroundService.class : CameraForegroundService.class;
        Intent serviceIntent = new Intent(context, serviceClass).setAction(ACTION_RESTORE);
        try {
            ContextCompat.startForegroundService(context.getApplicationContext(), serviceIntent);
            return true;
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to restart the saved " + streamMode + " stream.", error);
            return false;
        }
    }

    public static void clearSavedStreamConfigurations(Context context) {
        if (context == null) return;
        context.getSharedPreferences(RESTART_PREFS, MODE_PRIVATE)
                .edit()
                .remove(CAMERA_RESTART_CONFIG_KEY)
                .remove(AUDIO_RESTART_CONFIG_KEY)
                .commit();
    }

    public static void clearSavedStreamConfiguration(Context context, String streamMode) {
        if (context == null || !isRestartableMode(streamMode)) return;
        context.getSharedPreferences(RESTART_PREFS, MODE_PRIVATE)
                .edit()
                .remove(restartConfigKey(streamMode))
                .commit();
    }

    @Override
    public synchronized int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_RESTORE.equals(intent.getAction())) {
            try {
                intent = restoreCameraConfiguration();
            } catch (Exception error) {
                Log.e(TAG, "Unable to restore the encrypted camera configuration.", error);
                clearRestartConfiguration();
                sendStatus("error", "The saved camera stream configuration could not be restored.");
                stopSelf(startId);
                return isRestartableMode(mode) ? START_STICKY : START_NOT_STICKY;
            }
            if (intent == null) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
        }
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopStreaming("stopped");
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_SWITCH_CAMERA.equals(intent.getAction())) {
            String requestedFacing = intent.getStringExtra(EXTRA_CAMERA_FACING);
            String commandId = intent.getStringExtra("commandId");
            if (stopped || (!starting && !(capturer instanceof CameraVideoCapturer))) {
                sendCameraSwitchStatus("camera_switch_error", "Camera stream is not active.", commandId, null);
                if (!starting && peerConnection == null) stopSelf(startId);
                return START_NOT_STICKY;
            }
            signalingExecutor.execute(() -> switchCamera(requestedFacing, commandId));
            return !stopped && "camera".equals(mode) ? START_STICKY : START_NOT_STICKY;
        }
        if (intent == null || !ACTION_START.equals(intent.getAction())) return START_NOT_STICKY;
        if (!stopped && (starting || peerConnection != null)) {
            String requestedFacing = intent.getStringExtra(EXTRA_CAMERA_FACING);
            if ("camera".equals(mode) && requestedFacing != null &&
                    !requestedFacing.equals(cameraFacing)) {
                signalingExecutor.execute(() -> switchCamera(requestedFacing, null));
            }
            sendStatus(starting ? "starting" : "started", null);
            return isRestartableMode(mode) ? START_STICKY : START_NOT_STICKY;
        }

        stopped = false;
        remoteDescriptionSet = false;
        receivedCandidates.clear();
        lastCommandId = "";
        code = intent.getStringExtra(EXTRA_CODE);
        uid = intent.getStringExtra(EXTRA_UID);
        parentUid = intent.getStringExtra(EXTRA_PARENT_UID);
        if (parentUid == null) parentUid = "";
        mode = intent.getStringExtra(EXTRA_MODE);
        cameraFacing = intent.getStringExtra(EXTRA_CAMERA_FACING);
        String refreshToken = intent.getStringExtra(EXTRA_REFRESH_TOKEN);
        String apiKey = intent.getStringExtra(EXTRA_API_KEY);
        String databaseUrl = intent.getStringExtra(EXTRA_DATABASE_URL);
        String iceServers = intent.getStringExtra(EXTRA_ICE_SERVERS);

        if (code == null || !code.matches("[A-Z0-9_-]{4,128}") || uid == null ||
                !uid.matches("[A-Za-z0-9_-]{1,128}") ||
                refreshToken == null || refreshToken.trim().isEmpty() ||
                apiKey == null || apiKey.trim().isEmpty() ||
                databaseUrl == null || databaseUrl.trim().isEmpty() ||
                iceServers == null || iceServers.trim().isEmpty()) {
            sendStatus("error", "Missing authenticated stream configuration.");
            clearRestartConfiguration();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if ("camera".equals(mode) || "audio".equals(mode)) {
            try {
                persistRestartConfiguration(intent);
            } catch (Exception error) {
                Log.e(TAG, "Unable to persist the encrypted camera configuration.", error);
                sendStatus("error", "Unable to securely save the camera stream configuration.");
                stopSelf(startId);
                return START_NOT_STICKY;
            }
        } else if ("screen".equals(mode)) {
            clearRestartConfiguration();
        }
        if (!isRestartableMode(mode) ||
                ("audio".equals(mode) != (this instanceof AudioForegroundService))) {
            sendStatus("error", "Unsupported native stream mode.");
            clearRestartConfiguration();
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if ("screen".equals(mode) && getResultData(intent) == null) {
            sendStatus("error", "Screen capture consent data is unavailable.");
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        try {
            createNotificationChannel();
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int serviceType = "screen".equals(mode)
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        : "audio".equals(mode)
                            ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                            : ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA |
                              ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                startForeground(notificationId(), notification, serviceType);
            } else {
                startForeground(notificationId(), notification);
            }
        } catch (RuntimeException error) {
            Log.e(TAG, "Unable to start the visible streaming service.", error);
            sendStatus("error", "Unable to start the foreground notification.");
            clearRestartConfiguration();
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        try {
            database = new FirebaseRtdbRestClient(apiKey, databaseUrl, refreshToken, uid);
        } catch (IllegalArgumentException error) {
            sendStatus("error", error.getMessage());
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        ACTIVE_STREAMS.put(mode, code);
        starting = true;
        Intent startIntent = intent;
        signalingExecutor.execute(() -> startStreaming(startIntent));
        return isRestartableMode(mode) ? START_STICKY : START_NOT_STICKY;
    }

    private static boolean isRestartableMode(String streamMode) {
        return "camera".equals(streamMode) || "audio".equals(streamMode);
    }

    private static String restartConfigKey(String streamMode) {
        return "audio".equals(streamMode) ? AUDIO_RESTART_CONFIG_KEY : CAMERA_RESTART_CONFIG_KEY;
    }

    private int notificationId() {
        if ("audio".equals(mode)) return AUDIO_NOTIFICATION_ID;
        if ("screen".equals(mode)) return SCREEN_NOTIFICATION_ID;
        return CAMERA_NOTIFICATION_ID;
    }

    private void persistRestartConfiguration(Intent intent) throws Exception {
        JSONObject config = new JSONObject();
        config.put(EXTRA_CODE, intent.getStringExtra(EXTRA_CODE));
        config.put(EXTRA_UID, intent.getStringExtra(EXTRA_UID));
        config.put(EXTRA_PARENT_UID, intent.getStringExtra(EXTRA_PARENT_UID));
        config.put(EXTRA_API_KEY, intent.getStringExtra(EXTRA_API_KEY));
        config.put(EXTRA_DATABASE_URL, intent.getStringExtra(EXTRA_DATABASE_URL));
        config.put(EXTRA_REFRESH_TOKEN, intent.getStringExtra(EXTRA_REFRESH_TOKEN));
        config.put(EXTRA_ICE_SERVERS, intent.getStringExtra(EXTRA_ICE_SERVERS));
        config.put(EXTRA_CAMERA_FACING, intent.getStringExtra(EXTRA_CAMERA_FACING));
        config.put(EXTRA_MODE, mode);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateRestartKey());
        byte[] ciphertext = cipher.doFinal(config.toString().getBytes(StandardCharsets.UTF_8));
        byte[] iv = cipher.getIV();
        byte[] encrypted = new byte[iv.length + ciphertext.length];
        System.arraycopy(iv, 0, encrypted, 0, iv.length);
        System.arraycopy(ciphertext, 0, encrypted, iv.length, ciphertext.length);
        boolean saved = getSharedPreferences(RESTART_PREFS, MODE_PRIVATE)
                .edit()
                .putString(restartConfigKey(mode), Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .commit();
        if (!saved) throw new IllegalStateException("Encrypted camera configuration could not be saved.");
    }

    private Intent restoreCameraConfiguration() throws Exception {
        String expectedMode = this instanceof AudioForegroundService ? "audio" : "camera";
        SharedPreferences preferences = getSharedPreferences(RESTART_PREFS, MODE_PRIVATE);
        String encoded = preferences.getString(restartConfigKey(expectedMode), null);
        if (encoded == null) return null;
        byte[] encrypted = Base64.decode(encoded, Base64.NO_WRAP);
        int ivLength = 12;
        if (encrypted.length <= ivLength) throw new IllegalArgumentException("Invalid encrypted configuration.");
        byte[] iv = new byte[ivLength];
        byte[] ciphertext = new byte[encrypted.length - ivLength];
        System.arraycopy(encrypted, 0, iv, 0, ivLength);
        System.arraycopy(encrypted, ivLength, ciphertext, 0, ciphertext.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateRestartKey(), new GCMParameterSpec(128, iv));
        JSONObject config = new JSONObject(new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8));
        if (!expectedMode.equals(config.optString(EXTRA_MODE))) {
            throw new IllegalArgumentException("Saved stream mode does not match the service.");
        }
        Intent restored = new Intent(this, getClass());
        restored.setAction(ACTION_START);
        restored.putExtra(EXTRA_CODE, config.getString(EXTRA_CODE));
        restored.putExtra(EXTRA_UID, config.getString(EXTRA_UID));
        restored.putExtra(EXTRA_PARENT_UID, config.getString(EXTRA_PARENT_UID));
        restored.putExtra(EXTRA_API_KEY, config.getString(EXTRA_API_KEY));
        restored.putExtra(EXTRA_DATABASE_URL, config.getString(EXTRA_DATABASE_URL));
        restored.putExtra(EXTRA_REFRESH_TOKEN, config.getString(EXTRA_REFRESH_TOKEN));
        restored.putExtra(EXTRA_ICE_SERVERS, config.getString(EXTRA_ICE_SERVERS));
        restored.putExtra(EXTRA_CAMERA_FACING, config.optString(EXTRA_CAMERA_FACING, "back"));
        restored.putExtra(EXTRA_MODE, expectedMode);
        return restored;
    }

    private SecretKey getOrCreateRestartKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        java.security.Key existingKey = keyStore.getKey(RESTART_KEY_ALIAS, null);
        if (existingKey instanceof SecretKey) return (SecretKey) existingKey;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                RESTART_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }

    private void clearRestartConfiguration() {
        getSharedPreferences(RESTART_PREFS, MODE_PRIVATE)
                .edit()
                .remove(restartConfigKey(this instanceof AudioForegroundService ? "audio" : "camera"))
                .apply();
    }

    private Intent getResultData(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class);
        }
        return intent.getParcelableExtra(EXTRA_RESULT_DATA);
    }

    private void startStreaming(Intent intent) {
        if (stopped) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (("camera".equals(mode) &&
                    (checkSelfPermission(android.Manifest.permission.CAMERA) !=
                            android.content.pm.PackageManager.PERMISSION_GRANTED ||
                     checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                            android.content.pm.PackageManager.PERMISSION_GRANTED)) ||
                    ("audio".equals(mode) &&
                     checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
                            android.content.pm.PackageManager.PERMISSION_GRANTED)) {
                    throw new IllegalStateException("The requested camera or microphone permission is required.");
                }
            }
            EglBase sharedEglBase = ensureEglBase();
            initializePeerConnectionFactory();
            if (!"audio".equals(mode)) {
                textureHelper = SurfaceTextureHelper.create("KidGuardCapture", sharedEglBase.getEglBaseContext());
                videoSource = factory.createVideoSource(false);
                capturer = createCapturer(intent);
                if (capturer == null) throw new IllegalStateException("No supported Android media capturer was found.");
                capturer.initialize(textureHelper, getApplicationContext(), videoSource.getCapturerObserver());
                capturer.startCapture(1280, 720, 20);
            }

            List<PeerConnection.IceServer> servers = parseIceServers(intent.getStringExtra(EXTRA_ICE_SERVERS));
            PeerConnection.RTCConfiguration config = new PeerConnection.RTCConfiguration(servers);
            config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
            config.iceTransportsType = PeerConnection.IceTransportsType.ALL;
            peerConnection = factory.createPeerConnection(config, new PeerConnection.Observer() {
                @Override public void onSignalingChange(PeerConnection.SignalingState state) {}
                @Override public void onIceConnectionChange(PeerConnection.IceConnectionState state) {
                    sendStatus(state == PeerConnection.IceConnectionState.CONNECTED ||
                            state == PeerConnection.IceConnectionState.COMPLETED ? "connected" : "connecting", null);
                }
                @Override public void onStandardizedIceConnectionChange(PeerConnection.IceConnectionState state) {}
                @Override public void onConnectionChange(PeerConnection.PeerConnectionState state) {}
                @Override public void onIceConnectionReceivingChange(boolean receiving) {}
                @Override public void onIceGatheringChange(PeerConnection.IceGatheringState state) {}
                @Override public void onIceCandidate(IceCandidate candidate) {
                    signalingExecutor.execute(() -> publishCandidate(candidate));
                }
                @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
                @Override public void onAddStream(org.webrtc.MediaStream stream) {}
                @Override public void onRemoveStream(org.webrtc.MediaStream stream) {}
                @Override public void onDataChannel(org.webrtc.DataChannel channel) {}
                @Override public void onRenegotiationNeeded() {}
                @Override public void onAddTrack(org.webrtc.RtpReceiver receiver, org.webrtc.MediaStream[] streams) {}
            });
            if (peerConnection == null) throw new IllegalStateException("WebRTC peer connection could not be created.");

            if (videoSource != null) {
                videoTrack = factory.createVideoTrack("kidguard-video", videoSource);
                peerConnection.addTrack(videoTrack, Collections.singletonList("kidguard-stream"));
            }
            if (!"screen".equals(mode)) {
                audioSource = factory.createAudioSource(new MediaConstraints());
                audioTrack = factory.createAudioTrack("kidguard-audio", audioSource);
                peerConnection.addTrack(audioTrack, Collections.singletonList("kidguard-stream"));
            }
            setVideoBitrate();
            JSONObject initialState = new JSONObject();
            initialState.put("status", "active");
            initialState.put("mode", mode);
            initialState.put("parentUid", parentUid);
            initialState.put("deviceId", code);
            long now = System.currentTimeMillis();
            initialState.put("startedAt", now);
            initialState.put("updatedAt", now);
            lastStreamStatusUpdateAt = now;
            if (stopped) return;
            database.patch(streamPath(), initialState);
            if (stopped) return;
            sendStatus("started", null);

            peerConnection.createOffer(new SdpObserver() {
                @Override public void onCreateSuccess(SessionDescription offer) {
                    if (stopped) return;
                    peerConnection.setLocalDescription(new SdpObserver() {
                        @Override public void onCreateSuccess(SessionDescription sdp) {}
                        @Override public void onSetSuccess() {
                            signalingExecutor.execute(() -> publishOffer(offer));
                        }
                        @Override public void onCreateFailure(String error) { fail(error); }
                        @Override public void onSetFailure(String error) { fail(error); }
                    }, offer);
                }
                @Override public void onSetSuccess() {}
                @Override public void onCreateFailure(String error) { fail(error); }
                @Override public void onSetFailure(String error) { fail(error); }
            }, new MediaConstraints());
            scheduleSignalingPoll();
        } catch (Exception error) {
            Log.e(TAG, "Native WebRTC startup failed.", error);
            fail(error.getMessage());
        } finally {
            starting = false;
        }
    }

    private synchronized void initializePeerConnectionFactory() {
        if (factory != null) return;
        EglBase sharedEglBase = ensureEglBase();
        if (!peerConnectionFactoryInitialized) {
            synchronized (CameraForegroundService.class) {
                if (!peerConnectionFactoryInitialized) {
                    PeerConnectionFactory.initialize(
                            PeerConnectionFactory.InitializationOptions.builder(getApplicationContext())
                                    .createInitializationOptions());
                    peerConnectionFactoryInitialized = true;
                }
            }
        }
        factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(sharedEglBase.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(sharedEglBase.getEglBaseContext()))
                .createPeerConnectionFactory();
    }

    private synchronized EglBase ensureEglBase() {
        if (eglBase == null) eglBase = EglBase.create();
        return eglBase;
    }

    private VideoCapturer createCapturer(Intent intent) {
        if ("screen".equals(mode)) {
            Intent resultData = getResultData(intent);
            projectionCallback = new MediaProjection.Callback() {
                @Override public void onStop() {
                    sendStatus("stopped", "Screen sharing permission was revoked.");
                    stopStreaming("stopped");
                }
            };
            return new ScreenCapturerAndroid(resultData, projectionCallback);
        }

        CameraEnumerator enumerator = new Camera2Enumerator(this);
        String[] devices = enumerator.getDeviceNames();
        boolean front = "front".equals(cameraFacing) || "user".equals(cameraFacing);
        for (String device : devices) {
            if (front == enumerator.isFrontFacing(device)) {
                VideoCapturer camera = enumerator.createCapturer(device, null);
                if (camera != null) return camera;
            }
        }
        for (String device : devices) {
            VideoCapturer camera = enumerator.createCapturer(device, null);
            if (camera != null) return camera;
        }
        return null;
    }

    private List<PeerConnection.IceServer> parseIceServers(String json) throws Exception {
        List<PeerConnection.IceServer> result = new ArrayList<>();
        JSONArray servers = new JSONArray(json);
        for (int i = 0; i < servers.length(); i++) {
            JSONObject server = servers.getJSONObject(i);
            Object urlsValue = server.opt("urls");
            if (urlsValue == null || JSONObject.NULL.equals(urlsValue)) continue;
            JSONArray urls = urlsValue instanceof JSONArray ? (JSONArray) urlsValue : new JSONArray().put(urlsValue);
            String username = server.optString("username", "");
            String credential = server.optString("credential", "");
            for (int j = 0; j < urls.length(); j++) {
                String url = urls.optString(j, "");
                if (url == null || url.trim().isEmpty() || "null".equalsIgnoreCase(url.trim())) continue;
                url = url.trim();
                PeerConnection.IceServer.Builder builder = PeerConnection.IceServer.builder(url);
                if (!username.isEmpty()) builder.setUsername(username);
                if (!credential.isEmpty()) builder.setPassword(credential);
                result.add(builder.createIceServer());
            }
        }
        if (result.isEmpty()) {
            result.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer());
        }
        return result;
    }

    private void setVideoBitrate() {
        for (org.webrtc.RtpSender sender : peerConnection.getSenders()) {
            if (sender.track() == null || !"video".equals(sender.track().kind())) continue;
            RtpParameters parameters = sender.getParameters();
            if (!parameters.encodings.isEmpty()) {
                parameters.encodings.get(0).maxBitrateBps = "screen".equals(mode) ? 1_000_000 : 250_000;
                sender.setParameters(parameters);
            }
        }
    }

    private void publishOffer(SessionDescription offer) {
        if (stopped || database == null) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("type", offer.type.canonicalForm());
            payload.put("sdp", offer.description);
            payload.put("initiator", uid);
            payload.put("parentUid", parentUid);
            payload.put("deviceId", code);
            long now = System.currentTimeMillis();
            payload.put("timestamp", now);
            JSONObject update = new JSONObject();
            update.put("offer", payload);
            update.put("answer", JSONObject.NULL);
            update.put("childCandidates", JSONObject.NULL);
            update.put("status", "active");
            update.put("updatedAt", now);
            update.put("parentUid", parentUid);
            update.put("deviceId", code);
            database.patch(streamPath(), update);
            lastStreamStatusUpdateAt = now;
        } catch (Exception error) {
            fail("Unable to publish the WebRTC offer.");
        }
    }

    private void publishCandidate(IceCandidate candidate) {
        if (stopped || database == null) return;
        try {
            JSONObject value = new JSONObject();
            value.put("candidate", candidate.sdp);
            value.put("sdpMid", candidate.sdpMid);
            value.put("sdpMLineIndex", candidate.sdpMLineIndex);
            value.put("parentUid", parentUid);
            value.put("deviceId", code);
            database.put(streamPath() + "/childCandidates/" +
                    (System.currentTimeMillis() + candidateSequence.incrementAndGet()), value);
        } catch (Exception error) {
            Log.e(TAG, "Could not publish a WebRTC ICE candidate.", error);
        }
    }

    private void scheduleSignalingPoll() {
        signalingPoll = () -> signalingExecutor.execute(this::pollSignaling);
        mainHandler.postDelayed(signalingPoll, SIGNAL_POLL_MS);
    }

    private void pollSignaling() {
        if (stopped || database == null || peerConnection == null) return;
        try {
            JSONObject stream = database.get(streamPath());
            if (stream != null) {
                JSONObject answer = stream.optJSONObject("answer");
                if (!remoteDescriptionSet && answer != null && answer.has("sdp")) {
                    String type = answer.optString("type", "answer");
                    SessionDescription.Type sdpType = SessionDescription.Type.fromCanonicalForm(type);
                    SessionDescription remote = new SessionDescription(sdpType, answer.getString("sdp"));
                    peerConnection.setRemoteDescription(new SdpObserver() {
                        @Override public void onCreateSuccess(SessionDescription sdp) {}
                        @Override public void onSetSuccess() { remoteDescriptionSet = true; }
                        @Override public void onCreateFailure(String error) { fail(error); }
                        @Override public void onSetFailure(String error) { fail(error); }
                    }, remote);
                }
                JSONObject candidates = stream.optJSONObject("parentCandidates");
                if (candidates != null && remoteDescriptionSet) {
                    for (java.util.Iterator<String> keys = candidates.keys(); keys.hasNext();) {
                        String key = keys.next();
                        if (!receivedCandidates.add(key)) continue;
                        JSONObject item = candidates.optJSONObject(key);
                        if (item == null) continue;
                        peerConnection.addIceCandidate(new IceCandidate(
                                item.optString("sdpMid", null),
                                item.optInt("sdpMLineIndex"),
                                item.optString("candidate", "")));
                    }
                }
            }

            long now = System.currentTimeMillis();
            if (now - lastStreamStatusUpdateAt >= 20_000) {
                JSONObject status = new JSONObject();
                status.put("status", "active");
                status.put("updatedAt", now);
                status.put("parentUid", parentUid);
                status.put("deviceId", code);
                database.patch(streamPath(), status);
                lastStreamStatusUpdateAt = now;
            }

            JSONObject command = database.get("devices/" + code + "/control");
            if (command != null) {
                String name = command.optString("cmd", command.optString("command", ""));
                String commandId = command.optString("commandId", command.optString("id", ""));
                boolean unacknowledged = !command.optBoolean("acknowledged", true) ||
                        !command.optBoolean("ack", true);
                boolean commandMatchesMode =
                        ("camera".equals(mode) && (
                            "stopStream".equalsIgnoreCase(name) ||
                            "switchCamera".equalsIgnoreCase(name) ||
                            "startStream".equalsIgnoreCase(name) ||
                            "startCamera".equalsIgnoreCase(name))) ||
                        ("audio".equals(mode) && (
                            "stopAudio".equalsIgnoreCase(name) ||
                            "stopAudioStream".equalsIgnoreCase(name) ||
                            "startAudio".equalsIgnoreCase(name) ||
                            "startAudioStream".equalsIgnoreCase(name))) ||
                        ("screen".equals(mode) && (
                            "stopScreenShare".equalsIgnoreCase(name) ||
                            "startScreenShare".equalsIgnoreCase(name)));
                if (!commandId.isEmpty() && !commandId.equals(lastCommandId) &&
                        unacknowledged && commandMatchesMode) {
                    lastCommandId = commandId;
                    JSONObject ack = new JSONObject();
                    ack.put("acknowledged", true);
                    ack.put("ack", true);
                    ack.put("executedAt", System.currentTimeMillis());
                    ack.put("parentUid", parentUid);
                    ack.put("deviceId", code);
                    database.patch("devices/" + code + "/control", ack);
                    if ("stopStream".equalsIgnoreCase(name) ||
                            "stopScreenShare".equalsIgnoreCase(name) ||
                            "stopAudio".equalsIgnoreCase(name) ||
                            "stopAudioStream".equalsIgnoreCase(name)) {
                        stopStreaming("stopped");
                        return;
                    }
                    if ("switchCamera".equalsIgnoreCase(name)) {
                        switchCamera(command.optString("cameraFacing", cameraFacing), commandId);
                    }
                    if ("startStream".equalsIgnoreCase(name) || "startCamera".equalsIgnoreCase(name) ||
                            "startAudio".equalsIgnoreCase(name) ||
                            "startAudioStream".equalsIgnoreCase(name) ||
                            "startScreenShare".equalsIgnoreCase(name)) {
                        restartOfferForNewParent();
                    }
                }
            }
        } catch (Exception error) {
            Log.e(TAG, "Native WebRTC signaling poll failed.", error);
            sendStatus("signaling_error", "RTDB signaling temporarily failed.");
        }
        if (!stopped) scheduleSignalingPoll();
    }

    private void restartOfferForNewParent() {
        PeerConnection connection = peerConnection;
        if (connection == null || connection.signalingState() != PeerConnection.SignalingState.STABLE) return;

        remoteDescriptionSet = false;
        receivedCandidates.clear();
        MediaConstraints constraints = new MediaConstraints();
        constraints.mandatory.add(new MediaConstraints.KeyValuePair("IceRestart", "true"));
        connection.createOffer(new SdpObserver() {
            @Override public void onCreateSuccess(SessionDescription offer) {
                connection.setLocalDescription(new SdpObserver() {
                    @Override public void onCreateSuccess(SessionDescription sdp) {}
                    @Override public void onSetSuccess() {
                        signalingExecutor.execute(() -> publishOffer(offer));
                    }
                    @Override public void onCreateFailure(String error) { fail(error); }
                    @Override public void onSetFailure(String error) { fail(error); }
                }, offer);
            }
            @Override public void onSetSuccess() {}
            @Override public void onCreateFailure(String error) { fail(error); }
            @Override public void onSetFailure(String error) { fail(error); }
        }, constraints);
    }

    private void switchCamera(String requestedFacing, String commandId) {
        if (commandId != null && !commandId.isEmpty()) {
            if (commandId.equals(lastCommandId)) return;
            lastCommandId = commandId;
        }
        if (!(capturer instanceof CameraVideoCapturer) || stopped) {
            sendCameraSwitchStatus("camera_switch_error", "Camera stream is not active.", commandId, null);
            return;
        }
        boolean useFront = "front".equals(requestedFacing) || "user".equals(requestedFacing);
        String normalized = useFront ? "front" : "back";
        if (normalized.equals(cameraFacing)) {
            sendCameraSwitchStatus("camera_switched", null, commandId, normalized);
            return;
        }
        String cameraName = findFacingCamera(useFront);
        if (cameraName == null) {
            sendCameraSwitchStatus("camera_switch_error", "Requested camera lens is unavailable.", commandId, null);
            return;
        }
        try {
            ((CameraVideoCapturer) capturer).switchCamera(new CameraVideoCapturer.CameraSwitchHandler() {
                @Override public void onCameraSwitchDone(boolean isFrontCamera) {
                    cameraFacing = isFrontCamera ? "front" : "back";
                    String switchedFacing = cameraFacing;
                    signalingExecutor.execute(() -> {
                        try {
                            if (database != null && code != null) {
                                JSONObject update = new JSONObject();
                                update.put("cameraFacing", switchedFacing);
                                update.put("cameraSwitchedAt", System.currentTimeMillis());
                                database.patch(streamPath(), update);
                            }
                        } catch (Exception error) {
                            Log.e(TAG, "Unable to publish the active camera facing.", error);
                        }
                    });
                    sendCameraSwitchStatus("camera_switched", null, commandId, switchedFacing);
                }
                @Override public void onCameraSwitchError(String errorDescription) {
                    sendCameraSwitchStatus(
                            "camera_switch_error",
                            "Unable to switch camera: " + errorDescription,
                            commandId,
                            null);
                }
            }, cameraName);
        } catch (Exception error) {
            sendCameraSwitchStatus("camera_switch_error", "Unable to switch camera.", commandId, null);
        }
    }

    private void sendCameraSwitchStatus(String status, String message, String commandId, String facing) {
        Intent event = new Intent(ACTION_EVENT);
        event.setPackage(getPackageName());
        event.putExtra(EXTRA_STATUS, status);
        if (mode != null) event.putExtra(EXTRA_MODE, mode);
        if (message != null) event.putExtra("message", message);
        if (commandId != null) event.putExtra("commandId", commandId);
        if (facing != null) event.putExtra(EXTRA_CAMERA_FACING, facing);
        sendBroadcast(event);
    }

    private String findFacingCamera(boolean front) {
        CameraEnumerator enumerator = new Camera2Enumerator(this);
        for (String name : enumerator.getDeviceNames()) {
            if (front == enumerator.isFrontFacing(name)) return name;
        }
        return null;
    }

    private String streamPath() {
        return "devices/" + code +
                ("screen".equals(mode) ? "/screen" : "audio".equals(mode) ? "/audio" : "/stream");
    }

    private void fail(String message) {
        sendStatus("error", message == null ? "Native streaming failed." : message);
        stopStreaming("error");
    }

    private void stopStreaming(String finalStatus) {
        stopStreaming(finalStatus, true);
    }

    private synchronized void stopStreaming(String finalStatus, boolean publishStopState) {
        stopStreaming(finalStatus, publishStopState, true);
    }

    private synchronized void stopStreaming(
            String finalStatus,
            boolean publishStopState,
            boolean clearRestartConfiguration
    ) {
        if (stopped) return;
        stopped = true;
        starting = false;
        if (clearRestartConfiguration && isRestartableMode(mode)) clearRestartConfiguration();
        if (mode != null && code != null) ACTIVE_STREAMS.remove(mode, code);
        if (signalingPoll != null) mainHandler.removeCallbacks(signalingPoll);
        boolean stopUpdateQueued = false;
        try {
            if (publishStopState && database != null && code != null && mode != null) {
                JSONObject status = new JSONObject();
                status.put("status", finalStatus);
                status.put("stoppedAt", System.currentTimeMillis());
                status.put("parentUid", parentUid);
                status.put("deviceId", code);
                status.put("offer", JSONObject.NULL);
                status.put("answer", JSONObject.NULL);
                status.put("childCandidates", JSONObject.NULL);
                status.put("parentCandidates", JSONObject.NULL);
                FirebaseRtdbRestClient client = database;
                String path = streamPath();
                signalingExecutor.execute(() -> {
                    try {
                        client.patch(path, status);
                    } catch (Exception error) {
                        Log.e(TAG, "Unable to update stream stop status.", error);
                    } finally {
                        client.clearCredentials();
                    }
                });
                stopUpdateQueued = true;
            }
        } catch (Exception error) {
            Log.e(TAG, "Unable to prepare stream stop update.", error);
        }
        if (peerConnection != null) {
            peerConnection.close();
            peerConnection.dispose();
            peerConnection = null;
        }
        try {
            if (capturer != null) {
                capturer.stopCapture();
                capturer.dispose();
                capturer = null;
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        }
        if (videoTrack != null) { videoTrack.dispose(); videoTrack = null; }
        if (audioTrack != null) { audioTrack.dispose(); audioTrack = null; }
        if (videoSource != null) { videoSource.dispose(); videoSource = null; }
        if (audioSource != null) { audioSource.dispose(); audioSource = null; }
        if (textureHelper != null) { textureHelper.dispose(); textureHelper = null; }
        if (eglBase != null) { eglBase.release(); eglBase = null; }
        if (database != null && !stopUpdateQueued) {
            database.clearCredentials();
        }
        stopForeground(true);
        sendStatus(finalStatus, null);
        stopSelf();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Active KidGuard stream", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Shows while camera or screen sharing is active.");
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent stopIntent = new Intent(this, getClass());
        stopIntent.setAction(ACTION_STOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent stop = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? PendingIntent.getForegroundService(this, 0, stopIntent, flags)
                : PendingIntent.getService(this, 0, stopIntent, flags);

        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent open = PendingIntent.getActivity(this, 1, openIntent, flags);
        boolean screen = "screen".equals(mode);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(screen ? "Screen sharing is active" :
                        "audio".equals(mode) ? "Microphone stream is active" : "Camera stream is active")
                .setContentText(screen
                        ? "KidGuard is sharing this screen. Tap Stop to end."
                        : "audio".equals(mode)
                            ? "KidGuard microphone is in use. Tap Stop to end."
                            : "KidGuard camera and microphone are in use. Tap Stop to end.")
                .setContentIntent(open)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .addAction(0, "Stop stream", stop)
                .build();
    }

    private void sendStatus(String status, String message) {
        Intent event = new Intent(ACTION_EVENT);
        event.setPackage(getPackageName());
        event.putExtra(EXTRA_STATUS, status);
        if (mode != null) event.putExtra(EXTRA_MODE, mode);
        if (message != null) event.putExtra("message", message);
        sendBroadcast(event);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        sendStatus("task_removed", null);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        if (!stopped) stopStreaming("error", false, false);
        signalingExecutor.shutdown();
        if (factory != null) {
            factory.dispose();
            factory = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
