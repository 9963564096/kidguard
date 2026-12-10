import 'dart:async';
import 'dart:math';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart' as android_plugins;
import 'package:device_info_plus/device_info_plus.dart';
import 'package:firebase_database/firebase_database.dart';
import 'package:shared_preferences/shared_preferences.dart';

import '../../auth/auth_service.dart';
import '../data/models/telemetry_payload.dart';
import '../core/services/rtdb_client_service.dart';
import '../core/services/battery_service.dart';
import '../core/services/location_service.dart';
import '../core/services/notification_service.dart';
import '../core/services/call_log_service.dart';
import '../core/services/app_usage_service.dart';
import '../core/services/camera_stream_service.dart';
import '../core/services/screen_mirror_service.dart';
import '../core/services/audio_stream_service.dart';
import '../core/services/foreground_task_service.dart';

/// MVVM ViewModel coordinating Child Device real sensors, pairing lifecycle, and RTDB telemetry.
/// Strict production implementation: zero mock data, starts unpaired, reads real hardware sensors.
class ChildViewModel extends ChangeNotifier {
  final RtdbClientService _rtdbClient;
  final BatteryService batteryService;
  final LocationService locationService;
  final NotificationService notificationService;
  final CallLogService callLogService;
  final AppUsageService appUsageService;
  final CameraStreamService cameraStreamService;
  final ScreenMirrorService screenMirrorService;
  final AudioStreamService audioStreamService;
  final ForegroundTaskService foregroundTaskService;

  // State
  late String _deviceId;
  late String _pairingCode;
  bool _isPaired = false; // Strictly starts unpaired until claimed in RTDB
  Timer? _pairingCheckTimer;
  Timer? _heartbeatTimer;
  bool _heartbeatWriteInFlight = false;
  String? _parentUid;
  String? _accountUid;
  String? _childUid;
  String? _childId;
  int _secondsRemaining = 300;
  String? _guardianEmail;
  String? _guardianName;
  String? _guardianPhone;

  // Feature Toggles
  bool _locationEnabled = true;
  bool _notificationsEnabled = true;
  bool _appUsageEnabled = true;
  bool _callLogsEnabled = true;

  // Screen Mirroring State & Error Handling
  String? _screenMirrorError;
  bool _isRequestingScreenPermission = false;

  // Real Hardware Device Telemetry
  int? _batteryLevel;
  bool _isCharging = false;
  String _batteryStateStr = 'unknown';
  String _deviceModelName = 'Android Device (API 34)';
  bool _initializationStarted = false;

  ChildViewModel({
    RtdbClientService? rtdbClient,
    BatteryService? batteryService,
    LocationService? locationService,
    NotificationService? notificationService,
    CallLogService? callLogService,
    AppUsageService? appUsageService,
    CameraStreamService? cameraStreamService,
    ScreenMirrorService? screenMirrorService,
    AudioStreamService? audioStreamService,
    ForegroundTaskService? foregroundTaskService,
  })  : _rtdbClient = rtdbClient ?? RtdbClientService(),
        batteryService = batteryService ?? BatteryService(),
        locationService = locationService ?? LocationService(),
        notificationService = notificationService ?? NotificationService(),
        callLogService = callLogService ?? CallLogService(),
        appUsageService = appUsageService ?? AppUsageService(),
        cameraStreamService = cameraStreamService ?? CameraStreamService(),
        screenMirrorService = screenMirrorService ?? ScreenMirrorService(),
        audioStreamService = audioStreamService ?? AudioStreamService(),
        foregroundTaskService = foregroundTaskService ?? ForegroundTaskService() {
    
    _pairingCode = '';

    // Wire up screen mirror callbacks
    this.screenMirrorService.onError = (err) {
      _screenMirrorError = err;
      notifyListeners();
    };
    this.screenMirrorService.onFrameDispatched = (_) {
      notifyListeners();
    };
    this.screenMirrorService.onStreamingStateChanged = (isStreaming) {
      notifyListeners();
    };

    // Wire up real battery sensor listener
    this.batteryService.onBatteryUpdated = (data) {
      _batteryLevel = data.level;
      _isCharging = data.isCharging;
      _batteryStateStr = data.state;
      this.screenMirrorService.updateBattery(data.level);
      notifyListeners();
    };

    // Wire up real location listener
    this.locationService.onLocationUpdated = (payload) {
      notifyListeners();
    };

  }

  /// Sets the authenticated user UID from the auth service to enable account-based linking
  void setAuthenticatedUser(String uid, String email) {
    if (_initializationStarted) return;
    final authService = AuthService();
    if (!authService.isEmailPasswordAuthenticated || authService.currentUserId != uid) {
      throw StateError('Child setup requires the matching Email & Password account.');
    }
    _initializationStarted = true;
    _accountUid = uid;
    _parentUid = uid;
    _guardianEmail = email;
    _guardianName = "Account Owner";
    unawaited(_initializeDevice());
  }

  // Getters
  String get deviceId => _deviceId;
  String get pairingCode => _pairingCode;
  bool get isPaired => _isPaired;
  int get secondsRemaining => _secondsRemaining;
  bool get locationEnabled => _locationEnabled;
  bool get notificationsEnabled => _notificationsEnabled;
  bool get appUsageEnabled => _appUsageEnabled;
  bool get callLogsEnabled => _callLogsEnabled;
  int get batteryLevel => _batteryLevel ?? 0;
  bool get hasBatteryReading => _batteryLevel != null;
  bool get isCharging => _isCharging;
  String get batteryStateStr => _batteryStateStr;
  String get deviceModelName => _deviceModelName;
  String? get guardianName => _guardianName;
  String? get guardianPhone => _guardianPhone;
  String? get guardianEmail => _guardianEmail;

  // Real sensor readings (no static fake coordinates)
  double get latitude => locationService.lastLocation?.latitude ?? 0.0;
  double get longitude => locationService.lastLocation?.longitude ?? 0.0;
  double get speed => locationService.lastLocation?.speed ?? 0.0;
  double get accuracy => locationService.lastLocation?.accuracy ?? 0.0;
  String get locationAddress => locationService.lastLocation?.address ?? 'Awaiting real GPS hardware fix…';
  bool get hasValidLocationFix => locationService.hasValidFix;

  // Active Background Services Getters
  bool get isScreenMirroring => screenMirrorService.isScreenSharing;
  bool get isCameraStreaming => cameraStreamService.isStreaming;
  bool get isAudioStreaming => audioStreamService.isTransmitting;
  String get cameraFacing => cameraStreamService.cameraFacing;
  String? get screenMirrorError => _screenMirrorError;
  bool get isRequestingScreenPermission => _isRequestingScreenPermission;
  int get screenMirrorFps => screenMirrorService.targetFps;
  int get screenMirrorFrameCount => screenMirrorService.frameCount;

  /// Toggles remote camera stream (Parent-controlled)
  Future<void> toggleCameraStream() async {
    if (isCameraStreaming) {
      await cameraStreamService.stopStream(_deviceId);
    } else {
      await cameraStreamService.startStream(
        deviceId: _deviceId,
        parentUid: _parentUid ?? '',
        cameraFacing: 'back',
      );
    }
    notifyListeners();
  }

  /// Toggles one-way audio streaming
  Future<void> toggleAudioStream() async {
    await audioStreamService.toggleAudioStream(_deviceId, parentUid: _parentUid ?? '');
    notifyListeners();
  }

  /// Initializes device ID, reads real physical hardware info, and starts foreground protection
  Future<void> _initializeDevice() async {
    final authUser = await AuthService().ensureAuthenticatedUser();
    _childUid = authUser.uid;

    // 1. Fetch real physical Android hardware device model and stable ID
    await _detectPhysicalHardwareInfo();

    // Account identity is stable across sign-ins and reinstalls.
    final prefs = await SharedPreferences.getInstance();
    const deviceIdKey = 'kidguard_device_id';
    _deviceId = 'DEV_${_childUid!.toUpperCase()}';
    await prefs.setString(deviceIdKey, _deviceId);
    _childId = _deviceId;
    _pairingCode = await _loadOrCreateLockedPairingCode(_childUid!);

    // 3. Start Android 14 (API 34) Foreground Task Service
    await foregroundTaskService.startProtectionService(
      title: 'KidGuard Pro Protection',
      text: 'Synced with account: $_guardianEmail',
    );

    // 4. Initial Setup: Request MediaProjection & Foreground Service permissions ONCE
    await screenMirrorService.initializePermissionsOnce();

    // 5. Restore an existing parent binding before creating a pending bind.
    final deviceData = await _rtdbClient.getPath('devices/$_deviceId');
    final storedParentUid = deviceData is Map
        ? deviceData['parentUid']?.toString()
        : null;
    if (storedParentUid != null && storedParentUid.isNotEmpty) {
      _parentUid = storedParentUid;
      final existingChild = await _rtdbClient.getPath(
        'parents/$storedParentUid/children/$_deviceId',
      );
      if (existingChild is Map && existingChild['pairingCode'] != null) {
        _pairingCode = existingChild['pairingCode'].toString();
      } else if (deviceData is Map && deviceData['pairingCode'] != null) {
        _pairingCode = deviceData['pairingCode'].toString();
      }
      _isPaired = true;
      await _bindChildUidToDevice();
      _onPairingSuccess();
      notifyListeners();
    } else {
      _parentUid = _accountUid;
      final accountChild = await _rtdbClient.getPath(
        'parents/${_accountUid!}/children/$_deviceId',
      );
      if (accountChild is Map &&
          accountChild['parentUid'] is String &&
          (accountChild['parentUid'] as String).isNotEmpty) {
        _parentUid = accountChild['parentUid'].toString();
        _isPaired = true;
        _pairingCode = accountChild['pairingCode']?.toString() ?? _pairingCode;
        await _bindChildUidToDevice();
        _onPairingSuccess();
        notifyListeners();
      } else {
        // Not linked yet: Check if we have an active pending bind for this account
        final pendingBinds = await _rtdbClient.getPath('pending_binds', queryParams: {
          'orderBy': 'parentUid',
          'equalTo': _accountUid!,
        });

        if (pendingBinds != null && pendingBinds is Map && pendingBinds.isNotEmpty) {
          // Use existing pending code
          final firstKey = pendingBinds.keys.first;
          _pairingCode = firstKey;
        } else {
          // Create new pending bind
          await _publishPendingBind();
        }
        await _bindChildUidToDevice();
        _startPairingCheckTimer();
      }
    }

    _startHeartbeat();
    _subscribeToNativeNotifications();
  }

  Future<String> _loadOrCreateLockedPairingCode(String uid) async {
    final codeRef = FirebaseDatabase.instance.ref('user_pairing_codes/$uid');
    var codeValue = (await codeRef.get()).value;

    if (codeValue == null) {
      final newCode = _generateFlashGetCode();
      try {
        await FirebaseDatabase.instance.ref().update({
          'user_pairing_codes/$uid': newCode,
          ..._pairingCodeDeviceUpdates(newCode, uid),
        });
        codeValue = newCode;
      } catch (error) {
        codeValue = (await codeRef.get()).value;
        if (codeValue == null) rethrow;
      }
    }

    if (codeValue is! String ||
        !RegExp(r'^FG-[A-Z0-9]{6}$', caseSensitive: false).hasMatch(codeValue)) {
      throw StateError('The account does not have a valid permanent pairing code.');
    }

    final prefs = await SharedPreferences.getInstance();
    await prefs.setString('kidguard_locked_pairing_code_$uid', codeValue);
    return codeValue;
  }

  Map<String, Object?> _pairingCodeDeviceUpdates(String code, String childUid) => {
        'devices/$code/deviceId': _deviceId,
        'devices/$code/childId': _deviceId,
        'devices/$code/childUid': childUid,
        'devices/$code/pairingCode': code,
        'devices/$code/deviceModelName': _deviceModelName,
        'devices/$_deviceId/deviceId': _deviceId,
        'devices/$_deviceId/childId': _deviceId,
        'devices/$_deviceId/childUid': childUid,
        'devices/$_deviceId/pairingCode': code,
        'devices/$_deviceId/deviceModelName': _deviceModelName,
      };

  /// Listens to native Android notifications via EventChannel
  void _subscribeToNativeNotifications() {
    const eventChannel = const android_plugins.EventChannel('com.kidguard.child/notifications');
    eventChannel.receiveBroadcastStream().listen((data) {
      if (!_notificationsEnabled || !_isPaired) return;
      if (data is Map) {
        final payload = NotificationPayload(
          id: '${data['packageName']}_${data['timestamp']}',
          appName: data['packageName'] ?? 'App Alert',
          title: data['title'] ?? 'No Title',
          text: data['text'] ?? 'No Text',
          packageName: data['packageName'] ?? 'unknown',
          timestamp: data['timestamp'] ?? DateTime.now().millisecondsSinceEpoch,
        );
        notificationService.pushNotification(
          pairingCode: _pairingCode,
          notification: payload,
        );
      }
    }, onError: (err) {
      debugPrint('Error in notification stream: $err');
    });
  }

  /// Detects real physical hardware brand and model using device_info_plus
  Future<void> _detectPhysicalHardwareInfo() async {
    try {
      final deviceInfo = DeviceInfoPlugin();
      if (!kIsWeb && defaultTargetPlatform == TargetPlatform.android) {
        final androidInfo = await deviceInfo.androidInfo;
        final brand = androidInfo.brand.isNotEmpty
            ? '${androidInfo.brand[0].toUpperCase()}${androidInfo.brand.substring(1)}'
            : 'Android';
        final sdk = androidInfo.version.sdkInt;
        final deviceModel = androidInfo.model;
        _deviceModelName = '$brand $deviceModel • Android (API $sdk)';
      } else {
        _deviceModelName = "Child's Physical Device • Android 14 (API 34)";
      }
    } catch (_) {
      _deviceModelName = 'Android Device (API 34)';
    }
    notifyListeners();
  }

  /// Publishes a one-time binding code record into /pending_binds
  /// Strictly enforces one active pairing code per parent account.
  Future<void> _publishPendingBind() async {
    if (_parentUid == null) return;
    await _bindChildUidToDevice();
    
    // 1. Cleanup: Check for any existing pending binds for this account and remove them
    try {
      final existing = await _rtdbClient.getPath('pending_binds', queryParams: {
        'orderBy': 'parentUid',
        'equalTo': _parentUid!,
      });
      
      if (existing != null && existing is Map) {
        for (var key in existing.keys) {
          await _rtdbClient.setPath('pending_binds/$key', null); // Delete stale code
        }
      }
    } catch (e) {
      debugPrint('Stale code cleanup note: $e');
    }

    // 2. Publish the new code
    final now = DateTime.now().millisecondsSinceEpoch;
    final payload = {
      'deviceId': _deviceId,
      'childId': _childId,
      'pairingCode': _pairingCode,
      'deviceModelName': _deviceModelName,
      'parentUid': _parentUid,
      'status': 'pending_bind',
      'createdAt': now,
    };

    await _rtdbClient.updatePath('pending_binds/$_pairingCode', payload);
    await _rtdbClient.updatePath('devices/$_deviceId', {
      'deviceId': _deviceId,
      'childId': _childId,
      'childUid': _childUid,
      'pairingCode': _pairingCode,
      'deviceModelName': _deviceModelName,
      'status': 'pending_bind',
    });
    await _rtdbClient.updatePath('devices/$_pairingCode', {
      'deviceId': _deviceId,
      'childId': _childId,
      'childUid': _childUid,
      'pairingCode': _pairingCode,
      'deviceModelName': _deviceModelName,
      'status': 'pending_bind',
    });
  }

  Future<void> _bindChildUidToDevice() async {
    final childUid = _childUid;
    if (childUid == null) throw StateError('Child Firebase Auth UID is unavailable.');

    final codeBinding = await FirebaseDatabase.instance
        .ref('devices/$_pairingCode/childUid')
        .runTransaction((currentValue) {
      if (currentValue == null || currentValue == childUid) {
        return Transaction.success(childUid);
      }
      return Transaction.abort();
    }, applyLocally: false);
    if (!codeBinding.committed || codeBinding.snapshot.value != childUid) {
      throw StateError('This pairing code is already bound to another child account.');
    }

    final stableRecord = await _rtdbClient.getPath('devices/$_deviceId');
    final existingStable = stableRecord is Map
        ? Map<String, dynamic>.from(stableRecord)
        : <String, dynamic>{};
    if (existingStable['parentUid'] != null &&
        existingStable['childUid'] != null &&
        existingStable['childUid'] != childUid) {
      throw StateError('This stable device is linked to a different child account.');
    }

    await FirebaseDatabase.instance.ref().update({
      'devices/$_pairingCode/deviceId': _deviceId,
      'devices/$_pairingCode/childId': _childId,
      'devices/$_pairingCode/childUid': childUid,
      'devices/$_pairingCode/pairingCode': _pairingCode,
      'devices/$_pairingCode/deviceModelName': _deviceModelName,
      'devices/$_deviceId/deviceId': _deviceId,
      'devices/$_deviceId/childId': _childId,
      'devices/$_deviceId/childUid': childUid,
      'devices/$_deviceId/pairingCode': _pairingCode,
      'devices/$_deviceId/deviceModelName': _deviceModelName,
    });
  }

  /// Publishes battery and device telemetry under the paired parent's record.
  Future<void> _publishTelemetryUpdate() async {
    if (_parentUid == null || !_isPaired) return;
    
    final now = DateTime.now().millisecondsSinceEpoch;
    final telemetry = {
      'batteryLevel': _batteryLevel ?? 0,
      'isCharging': _isCharging,
      'platform': 'android',
      'deviceModelName': _deviceModelName,
      'updatedAt': now,
    };

    await _rtdbClient.updatePath('parents/$_parentUid/children/$_childId/telemetry', telemetry);
  }

  /// Actively checks if a parent has claimed the pairing code in RTDB
  void _startPairingCheckTimer() {
    _pairingCheckTimer?.cancel();
    _pairingCheckTimer = Timer.periodic(const Duration(seconds: 4), (_) async {
      if (_isPaired) {
        _listenForRemoteCommands();
        return;
      }

      final stableDevice = await _rtdbClient.getPath('devices/$_deviceId');
      final parentUid = stableDevice is Map
          ? stableDevice['parentUid']?.toString()
          : null;
      if (parentUid != null && parentUid.isNotEmpty) {
        _parentUid = parentUid;
        final deviceData = await _rtdbClient.getPath(
          'parents/$parentUid/children/$_deviceId',
        );
        if (deviceData is Map && deviceData['pairingCode'] != null) {
          _pairingCode = deviceData['pairingCode'].toString();
        }
        _isPaired = true;
        _onPairingSuccess();
        notifyListeners();
        return;
      }

      final accountUid = _accountUid;
      if (accountUid == null) return;
      final deviceData = await _rtdbClient.getPath(
        'parents/$accountUid/children/$_deviceId',
      );
      if (deviceData is Map && deviceData['status'] == 'paired') {
        _parentUid = deviceData['parentUid']?.toString() ?? accountUid;
        _pairingCode = deviceData['pairingCode']?.toString() ?? _pairingCode;
        _isPaired = true;
        _onPairingSuccess();
        notifyListeners();
      }
    });
  }

  /// Automatically trigger services and initial telemetry sync upon real pairing
  void _onPairingSuccess() {
    if (_locationEnabled) {
      locationService.startTracking(
        pairingCode: _pairingCode,
        onUpdateToParent: (data) {
          if (_parentUid != null && _childId != null) {
            _rtdbClient.updatePath('parents/$_parentUid/children/$_childId/location', data);
            _rtdbClient.updatePath('devices/$_deviceId/location', data);
            _rtdbClient.updatePath('devices/$_pairingCode/location', data);
          }
        },
      );
    }
    batteryService.startMonitoring(
      pairingCode: _pairingCode,
      onUpdateToParent: (data) {
        if (_parentUid != null && _childId != null) {
          _rtdbClient.updatePath('parents/$_parentUid/children/$_childId/telemetry/battery', data);
          _rtdbClient.updatePath('devices/$_deviceId/telemetry/battery', data);
          _rtdbClient.updatePath('devices/$_pairingCode/telemetry/battery', data);
        }
      },
    );
    screenMirrorService.initializePermissionsOnce();
    screenMirrorService.startBackgroundCommandListener(_deviceId);
  }

  /// Checks for parent remote control commands under /devices/{deviceId}/control
  Future<void> _listenForRemoteCommands() async {
    final control = await _rtdbClient.getPath('devices/$_deviceId/control');
    if (control is Map<String, dynamic>) {
      final cmd = control['command'] as String?;
      final ack = control['acknowledged'] as bool? ?? false;

      if (cmd != null && !ack) {
        bool commandSuccess = true;
        String? commandError;

        try {
          final cmdLower = cmd.toLowerCase();
          if (cmdLower == 'startstream') {
            await cameraStreamService.startStream(
              deviceId: _deviceId,
              parentUid: _parentUid ?? control['parentUid']?.toString() ?? '',
            );
          } else if (cmdLower == 'stopstream') {
            await cameraStreamService.stopStream(_deviceId);
          } else if (cmdLower == 'switchcamera') {
            await cameraStreamService.switchCamera(
              deviceId: _deviceId,
              preferredFacing: control['cameraFacing'] as String?,
            );
          } else if (cmdLower == 'toggleaudiomute') {
            await cameraStreamService.toggleAudioMute(_deviceId);
          } else if (cmdLower == 'startscreenshare') {
            final started = await startScreenMirror();
            if (!started) {
              commandSuccess = false;
              commandError = _screenMirrorError ?? 'MediaProjection permission denied by child';
            }
          } else if (cmdLower == 'stopscreenshare') {
            await stopScreenMirror();
          } else if (cmdLower == 'startaudio' || cmdLower == 'startaudiostream') {
            await audioStreamService.startAudioStream(
              deviceId: _deviceId,
              parentUid: _parentUid ?? control['parentUid']?.toString() ?? '',
            );
          } else if (cmdLower == 'stopaudio' || cmdLower == 'stopaudiostream') {
            await audioStreamService.stopAudioStream(_deviceId);
          } else if (cmdLower == 'synclocation') {
            await locationService.syncCurrentLocation(_pairingCode);
          }
        } catch (e) {
          commandSuccess = false;
          commandError = e.toString();
        }

        await _rtdbClient.updatePath('devices/$_deviceId/control', {
          'acknowledged': true,
          'success': commandSuccess,
          'parentUid': _parentUid ?? control['parentUid']?.toString(),
          'deviceId': _deviceId,
          if (commandError != null) 'error': commandError,
          'executedAt': DateTime.now().millisecondsSinceEpoch,
        });
        notifyListeners();
      }
    }
  }

  /// Requests MediaProjection & Foreground Service permissions ONCE during initial setup
  Future<bool> initializeScreenMirrorPermissions() async {
    _screenMirrorError = null;
    _isRequestingScreenPermission = true;
    notifyListeners();

    final granted = await screenMirrorService.initializePermissionsOnce();
    _isRequestingScreenPermission = false;
    if (!granted) {
      _screenMirrorError = 'Screen mirror permission denied during initial setup';
    }
    notifyListeners();
    return granted;
  }

  /// Starts Screen Mirroring with full MediaProjection permission check and error handling
  Future<bool> startScreenMirror({int fps = 12}) async {
    _screenMirrorError = null;
    _isRequestingScreenPermission = true;
    notifyListeners();

    final deviceId = _deviceId.trim();
    if (deviceId.isEmpty) {
      _isRequestingScreenPermission = false;
      _screenMirrorError = 'Device ID is required to start screen share';
      notifyListeners();
      return false;
    }

    try {
      final success = await screenMirrorService.startScreenShare(
        deviceId: deviceId,
        parentUid: _parentUid ?? '',
        fps: fps,
        batteryLevel: _batteryLevel ?? 100,
        deviceModel: _deviceModelName,
      );

      _isRequestingScreenPermission = false;
      if (!success && _screenMirrorError == null) {
        _screenMirrorError = 'Screen capture could not be initiated';
      }
      notifyListeners();
      return success;
    } catch (e) {
      _isRequestingScreenPermission = false;
      _screenMirrorError = 'Screen mirror exception: $e';
      notifyListeners();
      return false;
    }
  }

  /// Stops Screen Mirroring cleanly
  Future<bool> stopScreenMirror() async {
    _isRequestingScreenPermission = false;
    final deviceId = _deviceId.trim();
    if (deviceId.isEmpty) {
      _screenMirrorError = 'Device ID is required to stop screen share';
      notifyListeners();
      return false;
    }

    final success = await screenMirrorService.stopScreenShare(
      deviceId: deviceId,
    );
    _screenMirrorError = null;
    notifyListeners();
    return success;
  }

  /// Toggles Screen Mirroring on or off
  Future<void> toggleScreenMirror() async {
    if (isScreenMirroring) {
      await stopScreenMirror();
    } else {
      await startScreenMirror();
    }
  }

  void clearScreenMirrorError() {
    _screenMirrorError = null;
    notifyListeners();
  }

  /// Publishes one epoch-millisecond heartbeat to the device and paired-parent records.
  void _startHeartbeat() {
    _heartbeatTimer?.cancel();
    Future<void> publishHeartbeat() async {
      if (_heartbeatWriteInFlight) return;
      _heartbeatWriteInFlight = true;
      final now = DateTime.now().millisecondsSinceEpoch;
      final heartbeat = <String, Object?>{
        'online': true,
        'isOnline': true,
        'lastHeartbeat': now,
        'lastSeen': now,
        'ts': now,
        'presence': {
          'online': true,
          'heartbeatAt': now,
          'lastSeen': now,
        },
      };
      final updates = <String, Object?>{};
      heartbeat.forEach((key, value) {
        updates['devices/$_deviceId/$key'] = value;
      });
      if (_isPaired && _parentUid != null && _childId != null) {
        heartbeat.forEach((key, value) {
          updates['parents/$_parentUid/children/$_childId/$key'] = value;
        });
      }

      try {
        await FirebaseDatabase.instance.ref().update(updates);
      } catch (error) {
        debugPrint('RTDB heartbeat update failed: $error');
      } finally {
        _heartbeatWriteInFlight = false;
      }
    }

    unawaited(publishHeartbeat());
    _heartbeatTimer = Timer.periodic(
      const Duration(seconds: 30),
      (_) => unawaited(publishHeartbeat()),
    );
  }

  // Feature Toggle Handlers
  void toggleLocation(bool value) {
    _locationEnabled = value;
    if (_locationEnabled && _isPaired) {
      locationService.startTracking(pairingCode: _pairingCode);
    } else {
      locationService.stopTracking();
    }
    notifyListeners();
  }

  void toggleNotifications(bool value) {
    _notificationsEnabled = value;
    notifyListeners();
  }

  void toggleAppUsage(bool value) {
    _appUsageEnabled = value;
    notifyListeners();
  }

  void toggleCallLogs(bool value) {
    _callLogsEnabled = value;
    notifyListeners();
  }

  /// Unlinks child device while retaining its permanent account pairing code.
  Future<void> unlinkDevice() async {
    locationService.stopTracking();
    batteryService.stopMonitoring();
    cameraStreamService.stopStream(_deviceId);
    final deviceId = _deviceId.trim();
    if (deviceId.isNotEmpty) {
      await screenMirrorService.stopScreenShare(deviceId: deviceId);
    }
    await audioStreamService.stopAudioStream(_deviceId);

    final oldParentUid = _parentUid;
    await FirebaseDatabase.instance.ref().update({
      if (oldParentUid != null && oldParentUid != _accountUid)
        'parents/$oldParentUid/children/$_deviceId': null,
      'devices/$_deviceId/parentUid': null,
      'devices/$_deviceId/status': 'unpaired',
      'devices/$_deviceId/isPaired': false,
      'devices/$_pairingCode/parentUid': null,
      'devices/$_pairingCode/status': 'unpaired',
      'devices/$_pairingCode/isPaired': false,
    });

    _parentUid = _accountUid;
    _isPaired = false;
    await _publishPendingBind();
    notifyListeners();
  }

  /// Clears the pairing without deleting its permanent account code.
  Future<void> deleteChildDevice(String deviceCode) async {
    if (deviceCode != _deviceId && deviceCode != _pairingCode) {
      throw ArgumentError.value(deviceCode, 'deviceCode', 'Not this child device.');
    }
    await unlinkDevice();
  }

  String _generateFlashGetCode() {
    const chars = '0123456789ABCDEFGHJKLMNPQRSTUVWXYZ';
    final rand = Random();
    final randomPart = List.generate(6, (index) => chars[rand.nextInt(chars.length)]).join();
    return 'FG-$randomPart';
  }

  @override
  void dispose() {
    _pairingCheckTimer?.cancel();
    _heartbeatTimer?.cancel();
    batteryService.dispose();
    locationService.dispose();
    screenMirrorService.dispose();
    cameraStreamService.dispose();
    audioStreamService.dispose();
    super.dispose();
  }
}
