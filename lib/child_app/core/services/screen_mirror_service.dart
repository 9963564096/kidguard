import 'dart:async';
import 'package:flutter/services.dart';
import '../../data/models/telemetry_payload.dart';
import 'rtdb_client_service.dart';
import 'foreground_task_service.dart';

/// Flutter bridge for Native Android MediaProjection Screen Mirroring.
/// Enforces deviceId as the primary live key across RTDB paths and native calls.
class ScreenMirrorService {
  static const MethodChannel _nativeChannel =
      MethodChannel('com.kidguard.app/screen_capture');

  final RtdbClientService _rtdbClient;
  final ForegroundTaskService _foregroundService;

  Timer? _backgroundListenerTimer;
  Timer? _statsTimer;

  bool _isDisposed = false;
  bool _isStreaming = false;
  bool _hasMediaProjectionConsent = false;
  bool _permissionsRequestedOnce = false;
  String _currentDeviceId = '';
  String _parentUid = '';

  int _targetFps = 12;
  String _activeApp = 'Active Screen';
  int _batteryLevel = 100;
  String _deviceModel = 'Android Device';
  int _frameCount = 0;
  String _lastProcessedCommandId = '';
  String? _lastError;

  void Function(String error)? onError;
  void Function(ScreenFramePayload payload)? onFrameDispatched;
  void Function(bool isStreaming)? onStreamingStateChanged;

  ScreenMirrorService({
    RtdbClientService? rtdbClient,
    ForegroundTaskService? foregroundService,
  })  : _rtdbClient = rtdbClient ?? RtdbClientService(),
        _foregroundService = foregroundService ?? ForegroundTaskService();

  bool get isDisposed => _isDisposed;
  bool get isScreenSharing => _isStreaming;
  bool get isStreaming => _isStreaming;
  bool get hasMediaProjectionConsent => _hasMediaProjectionConsent;
  bool get permissionsRequestedOnce => _permissionsRequestedOnce;
  int get targetFps => _targetFps;
  String get activeApp => _activeApp;
  int get frameCount => _frameCount;
  String? get lastError => _lastError;

  String _normalizeDeviceId(String raw) => raw.trim();

  String? _screenPathFor(String deviceId) {
    final clean = _normalizeDeviceId(deviceId);
    if (clean.isEmpty) return null;
    return 'devices/$clean/screen';
  }

  void _emitError(String message) {
    if (_isDisposed) return;
    _lastError = message;
    onError?.call(message);
  }

  void _emitStreamingState(bool streaming) {
    if (_isDisposed) return;
    onStreamingStateChanged?.call(streaming);
  }

  void _cancelAllTimers() {
    _backgroundListenerTimer?.cancel();
    _backgroundListenerTimer = null;
    _statsTimer?.cancel();
    _statsTimer = null;
  }

  /// Requests native MediaProjection consent once during initial setup
  Future<bool> initializePermissionsOnce() async {
    if (_isDisposed) return false;
    if (_hasMediaProjectionConsent) return true;
    _permissionsRequestedOnce = true;

    try {
      final granted = await _nativeChannel.invokeMethod<bool>(
            'requestMediaProjectionConsent',
          ) ??
          false;
      if (_isDisposed) return false;
      _hasMediaProjectionConsent = granted;
      return granted;
    } catch (e) {
      _hasMediaProjectionConsent = false;
      _emitError('Native MediaProjection consent failed: $e');
      return false;
    }
  }

  /// Starts continuous background listener on RTDB path: devices/{deviceId}/screen
  void startBackgroundCommandListener(String deviceId) {
    if (_isDisposed) return;
    final cleanDeviceId = _normalizeDeviceId(deviceId);
    if (cleanDeviceId.isEmpty) return;

    if (_currentDeviceId == cleanDeviceId &&
        _backgroundListenerTimer != null &&
        _backgroundListenerTimer!.isActive) {
      return;
    }

    _currentDeviceId = cleanDeviceId;
    _backgroundListenerTimer?.cancel();

    unawaited(_checkRemoteScreenState());
    _backgroundListenerTimer = Timer.periodic(
      const Duration(milliseconds: 1000),
      (_) {
        if (_isDisposed) return;
        unawaited(_checkRemoteScreenState());
      },
    );
  }

  Future<void> _checkRemoteScreenState() async {
    if (_isDisposed) return;
    final path = _screenPathFor(_currentDeviceId);
    if (path == null) return;

    try {
      final screenNode = await _rtdbClient.getPath(path);
      if (_isDisposed || screenNode is! Map<String, dynamic>) return;

      _parentUid = screenNode['parentUid']?.toString() ?? _parentUid;
      final status =
          (screenNode['status'] as String? ?? '').toLowerCase().trim();
      final command =
          (screenNode['command'] as String? ?? '').toLowerCase().trim();
      final commandId = screenNode['commandId']?.toString() ?? '';
      final isSharing =
          screenNode['isSharing'] is bool ? screenNode['isSharing'] as bool : null;

      final mirrorRequested = status == 'mirroring' ||
          command == 'startscreenshare' ||
          command == 'start' ||
          (isSharing == true && status != 'standby' && status != 'stopped');

      final standbyRequested = status == 'standby' ||
          status == 'stopped' ||
          command == 'stopscreenshare' ||
          command == 'stop' ||
          isSharing == false;

      if (mirrorRequested && !_isStreaming) {
        await _startNativeScreenCapture();
      } else if (standbyRequested && _isStreaming) {
        await _stopNativeScreenCapture();
      }

      if (_isDisposed) return;

      if (commandId.isNotEmpty && commandId != _lastProcessedCommandId) {
        _lastProcessedCommandId = commandId;
        await _rtdbClient.updatePath(path, {
          'commandAcknowledged': true,
          'acknowledgedAt': DateTime.now().millisecondsSinceEpoch,
          'parentUid': _parentUid,
          'deviceId': _currentDeviceId,
        });
      }
    } catch (_) {}
  }

  /// Starts real Native Android MediaProjection ForegroundService
  Future<bool> _startNativeScreenCapture() async {
    if (_isDisposed) return false;
    final path = _screenPathFor(_currentDeviceId);
    if (path == null) {
      _emitError('Invalid or empty deviceId for screen capture');
      return false;
    }
    if (_isStreaming) return true;

    try {
      final started = await _nativeChannel.invokeMethod<bool>(
            'startNativeProjection',
            {
              'deviceId': _currentDeviceId,
              'parentUid': _parentUid,
              'fps': _targetFps,
              'width': 1280,
              'height': 720,
            },
          ) ??
          false;

      if (_isDisposed) return false;

      if (!started) {
        _emitError('Native MediaProjection service did not start');
        return false;
      }

      _isStreaming = true;
      _hasMediaProjectionConsent = true;
      _frameCount = 0;

      await _rtdbClient.updatePath(path, {
        'status': 'mirroring',
        'isSharing': true,
        'fps': _targetFps,
        'activeApp': _activeApp,
        'deviceModel': _deviceModel,
        'batteryLevel': _batteryLevel,
        'source': 'native_media_projection',
        'mediaProjectionActive': true,
        'startedAt': DateTime.now().millisecondsSinceEpoch,
        'updatedAt': DateTime.now().toIso8601String(),
        'parentUid': _parentUid,
        'deviceId': _currentDeviceId,
      });

      if (_isDisposed) return false;

      _statsTimer?.cancel();
      _statsTimer = Timer.periodic(const Duration(seconds: 1), (_) {
        if (_isDisposed || !_isStreaming) return;
        _frameCount += _targetFps;
      });

      await _foregroundService.updateNotification(
        title: 'KidGuard Screen Mirroring Active',
        text: 'Live display streaming via Native MediaProjection',
      );

      _emitStreamingState(true);
      return true;
    } catch (e) {
      _isStreaming = false;
      _emitError('Failed to start native screen capture: $e');
      return false;
    }
  }

  /// Stops Native MediaProjection ForegroundService cleanly (no startForegroundService)
  Future<bool> _stopNativeScreenCapture() async {
    final path = _screenPathFor(_currentDeviceId);
    if (!_isStreaming) return true;

    _isStreaming = false;
    _statsTimer?.cancel();
    _statsTimer = null;

    try {
      await _nativeChannel.invokeMethod<void>('stopNativeProjection');

      if (!_isDisposed && path != null) {
        await _rtdbClient.updatePath(path, {
          'status': 'standby',
          'isSharing': false,
          'mediaProjectionActive': false,
          'pausedAt': DateTime.now().millisecondsSinceEpoch,
          'updatedAt': DateTime.now().toIso8601String(),
          'parentUid': _parentUid,
          'deviceId': _currentDeviceId,
        });
      }

      if (!_isDisposed) {
        await _foregroundService.updateNotification(
          title: 'KidGuard Protection Active',
          text: 'Continuous telemetry sync active',
        );
        _emitStreamingState(false);
      }
      return true;
    } catch (e) {
      _emitError('Error stopping native screen capture: $e');
      return false;
    }
  }

  /// API: Starts screen share with required deviceId
  Future<bool> startScreenShare({
    required String deviceId,
    String parentUid = '',
    int fps = 12,
    String? activeApp,
    int? batteryLevel,
    String? deviceModel,
  }) async {
    if (_isDisposed) return false;
    final cleanDeviceId = _normalizeDeviceId(deviceId);
    if (cleanDeviceId.isEmpty) {
      _emitError('deviceId is required to start screen share');
      return false;
    }

    _currentDeviceId = cleanDeviceId;
    _parentUid = parentUid;
    _targetFps = fps.clamp(1, 25);
    if (activeApp != null) _activeApp = activeApp;
    if (batteryLevel != null) _batteryLevel = batteryLevel;
    if (deviceModel != null) _deviceModel = deviceModel;

    startBackgroundCommandListener(_currentDeviceId);
    return await _startNativeScreenCapture();
  }

  /// API: Stops screen share with required deviceId
  Future<bool> stopScreenShare({
    required String deviceId,
  }) async {
    final cleanDeviceId = _normalizeDeviceId(deviceId);
    if (cleanDeviceId.isEmpty) {
      _emitError('deviceId is required to stop screen share');
      return false;
    }

    _currentDeviceId = cleanDeviceId;
    return await _stopNativeScreenCapture();
  }

  void updateActiveApp(String appName) {
    if (_isDisposed) return;
    _activeApp = appName;
  }

  void updateBattery(int battery) {
    if (_isDisposed) return;
    _batteryLevel = battery;
  }

  void dispose() {
    if (_isDisposed) return;
    _isDisposed = true;
    _cancelAllTimers();
    unawaited(_stopNativeScreenCapture());
  }
}