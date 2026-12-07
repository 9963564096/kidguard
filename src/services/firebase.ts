import { sendEmailVerification } from "firebase/auth";
import { ref, set, update, onValue, get, remove, runTransaction } from "firebase/database";
import firebaseConfig from "../../firebase-applet-config.json";
import {
  auth,
  db,
  ensureAuthenticatedUser,
  isEmailPasswordUser,
  waitForAuthInitialization,
  onAuthStateChanged,
  norm,
  pathRef,
  signInWithEmail,
  signUpWithEmail,
  signOut,
  claimCode,
  startHeartbeat,
  pushData,
  watchData,
  isDeviceLive,
  sendCmd,
  watchCmd,
  ackCmd,
  startStreamNode,
  updateStreamStatus,
  sendSDP,
  watchSDP,
  addIce,
  watchIce,
  stopStreamNode,
  type StreamMode,
} from "./rtdb";

export {
  auth,
  db,
  ensureAuthenticatedUser,
  isEmailPasswordUser,
  waitForAuthInitialization,
  onAuthStateChanged,
  sendEmailVerification,
  norm,
  pathRef,
  signInWithEmail,
  signUpWithEmail,
  signOut,
  claimCode,
  startHeartbeat,
  pushData,
  watchData,
  isDeviceLive,
  sendCmd,
  watchCmd,
  ackCmd,
  startStreamNode,
  updateStreamStatus,
  sendSDP,
  watchSDP,
  addIce,
  watchIce,
  stopStreamNode,
  type StreamMode,
};
export { detectDeviceName, syncDeviceName } from "./deviceName";

export const database = db;

export interface ChildSessionTeardownOptions {
  markOfflineInRtdb: boolean;
  clearSession: boolean;
}

export class ChildPresenceUpdateError extends Error {
  constructor() {
    super("Child presence could not be marked offline before sign-out.");
    this.name = "ChildPresenceUpdateError";
  }
}

interface ChildPresenceContext {
  deviceId: string;
  parentUid?: string;
}

const childSessionCleanups = new Set<
  (options: ChildSessionTeardownOptions) => void | Promise<void>
>();
let childPresenceContext: ChildPresenceContext | null = null;
let childTeardownPromise: Promise<void> | null = null;

export const registerChildSessionCleanup = (
  cleanup: (options: ChildSessionTeardownOptions) => void | Promise<void>
) => {
  childSessionCleanups.add(cleanup);
  return () => {
    childSessionCleanups.delete(cleanup);
  };
};

export const setChildPresenceContext = (context: ChildPresenceContext | null) => {
  childPresenceContext = context;
};

export const stopAllChildMonitoringAndStreams = (
  options: ChildSessionTeardownOptions
): Promise<void> => {
  if (childTeardownPromise) return childTeardownPromise;

  const context = childPresenceContext;
  const cleanups = Array.from(childSessionCleanups);
  childSessionCleanups.clear();
  childPresenceContext = null;
  const cleanupTasks = cleanups.map((cleanup) => {
    try {
      return Promise.resolve(cleanup(options));
    } catch (error) {
      return Promise.reject(error);
    }
  });

  childTeardownPromise = (async () => {
    if (options.clearSession && typeof localStorage !== "undefined") {
      localStorage.removeItem("kidguard_user");
    }

    const cleanupResults = await Promise.allSettled(cleanupTasks);
    const cleanupFailure = cleanupResults.find(
      (result): result is PromiseRejectedResult => result.status === "rejected"
    );

    let presenceFailure: unknown;
    const teardownUser = auth.currentUser;
    if (options.markOfflineInRtdb && context?.deviceId && isEmailPasswordUser(teardownUser)) {
      const deviceId = norm(context.deviceId);
      try {
        const deviceSnap = await get(pathRef(deviceId));
        if (isEmailPasswordUser(auth.currentUser) && auth.currentUser.uid === teardownUser.uid) {
          const device = deviceSnap.val() || {};
          const lastHeartbeat =
            device.lastHeartbeat ?? device.presence?.heartbeatAt ?? 0;
          const now = Date.now();
          const updates: Record<string, unknown> = {
            [`devices/${deviceId}/online`]: false,
            [`devices/${deviceId}/isOnline`]: false,
            [`devices/${deviceId}/lastSeen`]: now,
            [`devices/${deviceId}/presence/online`]: false,
            [`devices/${deviceId}/presence/lastSeen`]: now,
            [`devices/${deviceId}/presence/heartbeatAt`]: lastHeartbeat,
          };
          const parentUid = context.parentUid || device.parentUid;
          if (typeof parentUid === "string" && parentUid) {
            updates[`parents/${parentUid}/children/${deviceId}/online`] = false;
            updates[`parents/${parentUid}/children/${deviceId}/isOnline`] = false;
            updates[`parents/${parentUid}/children/${deviceId}/lastSeen`] = now;
            updates[`parents/${parentUid}/children/${deviceId}/presence/online`] = false;
            updates[`parents/${parentUid}/children/${deviceId}/presence/lastSeen`] = now;
            updates[`parents/${parentUid}/children/${deviceId}/presence/heartbeatAt`] = lastHeartbeat;
          }
          await update(ref(db), updates);
        } else {
          throw new Error("Firebase user changed during child sign-out cleanup.");
        }
      } catch (error) {
        console.error("Child presence could not be marked offline before sign-out:", error);
        presenceFailure = error;
      }
    }

    cleanupResults.forEach((result) => {
      if (result.status === "rejected") {
        console.error("Child session teardown failed:", result.reason);
      }
    });
    if (presenceFailure) {
      childPresenceContext = context;
      throw new ChildPresenceUpdateError();
    }
    if (cleanupFailure) throw cleanupFailure.reason;
  })().finally(() => {
    childTeardownPromise = null;
  });

  return childTeardownPromise;
};

export const getNativeStreamingCredentials = async () => {
  const user = await ensureAuthenticatedUser();
  const serializedUser: unknown = user.toJSON();
  if (!serializedUser || typeof serializedUser !== "object") {
    throw new Error("Firebase did not provide native streaming credentials.");
  }
  const tokenManager = (serializedUser as Record<string, unknown>).stsTokenManager;
  if (!tokenManager || typeof tokenManager !== "object") {
    throw new Error("Firebase refresh credentials are unavailable for native streaming.");
  }
  const refreshToken = (tokenManager as Record<string, unknown>).refreshToken;
  if (typeof refreshToken !== "string" || !refreshToken) {
    throw new Error("Firebase refresh credentials are unavailable for native streaming.");
  }
  const idToken = await user.getIdToken();
  if (!idToken) throw new Error("Firebase ID token is unavailable for native streaming.");
  const databaseURL = db.app.options.databaseURL;
  if (!databaseURL) throw new Error("Firebase Realtime Database URL is unavailable for native streaming.");
  if (!firebaseConfig.apiKey) throw new Error("Firebase API key is unavailable for native streaming.");

  return {
    uid: user.uid,
    idToken,
    refreshToken,
    apiKey: firebaseConfig.apiKey,
    databaseURL,
  };
};

export const sanitizeForRTDB = (data: any) =>
  JSON.parse(JSON.stringify(data ?? {}, (_, v) => (typeof v === "number" && !Number.isFinite(v) ? 0 : v)));

const subscribeAfterAuthentication = (subscribe: () => () => void) => {
  let cancelled = false;
  let unsubscribe: (() => void) | undefined;
  void ensureAuthenticatedUser().then(() => {
    if (!cancelled) unsubscribe = subscribe();
  }).catch((error) => console.error("Firebase authentication failed before RTDB subscription:", error));
  const unregisterCleanup = registerChildSessionCleanup(() => {
    cancelled = true;
    unsubscribe?.();
    unsubscribe = undefined;
  });
  return () => {
    cancelled = true;
    unsubscribe?.();
    unsubscribe = undefined;
    unregisterCleanup();
  };
};

export const bindChildUid = async (code: string, childUid: string) => {
  const user = await ensureAuthenticatedUser();
  if (childUid !== user.uid) throw new Error("Child UID must match the authenticated user.");
  const binding = await runTransaction(pathRef(code, "childUid"), (existingUid) => {
    if (existingUid == null || existingUid === childUid) return childUid;
    return;
  }, { applyLocally: false });
  if (!binding.committed || binding.snapshot.val() !== childUid) {
    throw new Error("This device is already bound to another child account.");
  }
};

const toList = (v: any) => (Array.isArray(v) ? v : v && typeof v === "object" ? Object.values(v) : []);

const makeCode = () => {
  const chars = "0123456789ABCDEFGHJKLMNPQRSTUVWXYZ";
  return `FG-${Array.from({ length: 6 }, () => chars[Math.floor(Math.random() * chars.length)]).join("")}`;
};

const getSavedUid = (): string | undefined => {
  if (auth.currentUser?.uid) return auth.currentUser.uid;
  try {
    return JSON.parse(localStorage.getItem("kidguard_user") || "{}")?.uid;
  } catch {
    return undefined;
  }
};

export const saveParentSession = (user: { uid: string; email: string }) =>
  localStorage.setItem("kidguard_user", JSON.stringify(user));

export const sendRemoteCommand = (code: string, command: string, extra: Record<string, any> = {}) =>
  sendCmd(code, command, { command, requestedAt: Date.now(), ...extra });

// ---------------- CONSOLE HELPERS (BUILT ON ./rtdb) ----------------
export interface DeviceVerificationResult {
  code: string;
  existsInRTDB: boolean;
  rtdbPath: string;
  deviceModelName: string;
  status: "online" | "ready" | "pending" | "paired" | "synced";
  platform: string;
  batteryLevel: number;
  lastSeen?: string;
  verified: boolean;
  rawData?: any;
}

export const getOrCreateChildPairingCode = async (
  uid: string,
  deviceId: string,
  modelName = "Child Device"
) => {
  const user = await ensureAuthenticatedUser();
  if (uid !== user.uid) throw new Error("Child UID must match the authenticated user.");
  const stableDeviceId = norm(deviceId);

  // 1. Check if this account already has linked child devices (supports multi-device)
  const childrenSnap = await get(ref(db, `parents/${uid}/children`));
  if (childrenSnap.exists()) {
    const childrenMap = childrenSnap.val() || {};
    const activeChildren = Object.values(childrenMap).filter(
      (c: any) =>
        c &&
        c.status !== "deleted" &&
        c.status !== "unpaired" &&
        c.isPaired !== false &&
        c.pairingCode
    ) as any[];

    const matchedByDevice = activeChildren.find((c) => norm(c.deviceId || "") === stableDeviceId);
    const existingChild = matchedByDevice;

    if (existingChild?.pairingCode) {
      const linkedCode = norm(existingChild.pairingCode);
      await set(ref(db, `user_pairing_codes/${uid}`), linkedCode).catch(() => {});
      await bindChildUid(linkedCode, user.uid);
      await ensureStableDeviceRecord(linkedCode, stableDeviceId, user.uid, modelName);
      return linkedCode;
    }
  }

  // 2. Check existing saved code for this user (verify it wasn't deleted)
  const snap = await get(ref(db, `user_pairing_codes/${uid}`));
  if (snap.exists() && snap.val()) {
    const savedCode = norm(snap.val());
    const devSnap = await get(pathRef(savedCode));
    const devData = devSnap.val();
    const savedDeviceId = norm(devData?.deviceId || "");
    if (
      devSnap.exists() &&
      devData?.status !== "deleted" &&
      devData?.status !== "unpaired" &&
      (!devData?.childUid || devData.childUid === user.uid) &&
      (!savedDeviceId || savedDeviceId === stableDeviceId)
    ) {
      await bindChildUid(savedCode, user.uid);
      await ensureStableDeviceRecord(savedCode, stableDeviceId, user.uid, modelName);
      return savedCode;
    }
  }

  // 3. First-time install only: generate a brand new pairing code
  const code = makeCode();
  const now = Date.now();
  await bindChildUid(code, user.uid);
  await update(ref(db), {
    [`user_pairing_codes/${uid}`]: code,
    [`devices/${code}/deviceId`]: deviceId,
    [`devices/${code}/childId`]: `child_${code}`,
    [`devices/${code}/pairingCode`]: code,
    [`devices/${code}/deviceModelName`]: modelName,
    [`devices/${code}/online`]: false,
    [`devices/${code}/isOnline`]: false,
    [`devices/${code}/ts`]: now,
    [`devices/${code}/lastSeen`]: new Date(now).toISOString(),
  });
  await ensureStableDeviceRecord(code, stableDeviceId, user.uid, modelName);
  return code;
};

const ensureStableDeviceRecord = async (
  code: string,
  deviceId: string,
  childUid: string,
  modelName: string
) => {
  const [legacySnap, stableSnap] = await Promise.all([
    get(pathRef(code)),
    get(pathRef(deviceId)),
  ]);
  const record = {
    ...(legacySnap.val() || {}),
    ...(stableSnap.val() || {}),
    deviceId,
    childUid,
    childId: deviceId,
    pairingCode: code,
    deviceModelName: modelName,
  };
  await bindChildUid(code, childUid);
  await update(pathRef(code), {
    deviceId,
    childId: deviceId,
    childUid,
    pairingCode: code,
    deviceModelName: modelName,
  });
  await update(pathRef(deviceId), record);
};

export const searchAndVerifyChildDevice = async (code: string): Promise<DeviceVerificationResult> => {
  await ensureAuthenticatedUser();
  const c = norm(code);
  if (!c || c.length < 4) {
    throw new Error("Please enter a valid binding code (e.g. FG-ABCDEF).");
  }
  const pendingSnap = await get(ref(db, `pending_binds/${c}`));
  const foundPending = pendingSnap.exists() ? pendingSnap.val() : null;
  const deviceSnap = !foundPending ? await get(pathRef(c)) : null;
  const foundData = foundPending || (deviceSnap?.exists() ? deviceSnap.val() : null);
  const foundPath = foundPending ? `pending_binds/${c}` : `devices/${c}`;

  return {
    code: c,
    existsInRTDB: Boolean(foundData),
    rtdbPath: `/${foundPath}`,
    deviceModelName: foundData?.deviceModelName || foundData?.modelName || `Device ${c}`,
    status: foundData?.status === "paired" || foundData?.status === "synced" ? "synced" : "ready",
    platform: foundData?.platform || "android",
    batteryLevel: foundData?.telemetry?.batteryLevel ?? foundData?.batteryLevel ?? 85,
    lastSeen: foundData?.lastSeen ? String(foundData.lastSeen) : new Date().toISOString(),
    verified: Boolean(foundData),
    rawData: foundData,
  };
};

export const pairChildDevice = async (parentUid: string, code: string, customModelName?: string) => {
  const user = await ensureAuthenticatedUser();
  if (parentUid !== user.uid) throw new Error("Parent UID must match the authenticated user.");
  const c = norm(code);
  if (!c) throw new Error("Invalid pairing code");
  const existing = (await claimCode(c, parentUid)) || {};
  const deviceIdValue = existing.deviceId;
  if (typeof deviceIdValue !== "string" || !deviceIdValue.trim()) {
    throw new Error("This pairing code is not linked to a child device ID. Reopen the child app and refresh its pairing code.");
  }
  const deviceId = norm(deviceIdValue);
  const childId = deviceId;
  const deviceModelName = customModelName?.trim() || existing.deviceModelName || `Device ${c}`;
  const now = Date.now();
  const [legacySnap, stableSnap, childSnap] = await Promise.all([
    get(pathRef(c)),
    get(pathRef(deviceId)),
    get(ref(db, `parents/${parentUid}/children/${deviceId}`)),
  ]);
  const childUid = existing.childUid || stableSnap.val()?.childUid || childSnap.val()?.childUid;
  if (typeof childUid !== "string" || !childUid.trim()) {
    throw new Error("The child account UID is missing for this pairing code. Reopen the child app and refresh its pairing code.");
  }
  for (const [recordName, record] of [
    ["device code", legacySnap.val()],
    ["stable device", stableSnap.val()],
    ["parent child", childSnap.val()],
  ] as const) {
    if (record?.parentUid != null && record.parentUid !== parentUid) {
      throw new Error(`The ${recordName} is already linked to another parent account. Unlink it there or use a new pairing code.`);
    }
    if (record?.childUid != null && record.childUid !== childUid) {
      throw new Error(`The ${recordName} is already bound to another child account. Use the child account that created this pairing code.`);
    }
  }
  const mergedDeviceRecord = {
    ...(legacySnap.val() || {}),
    ...(stableSnap.val() || {}),
    ...(childSnap.val() || {}),
    childId,
    deviceId,
    childUid,
    parentUid,
    pairingCode: c,
    deviceModelName,
    status: "paired",
    isPaired: true,
  };
  const online = isDeviceLive(mergedDeviceRecord);
  const heartbeatAt =
    mergedDeviceRecord.lastHeartbeat ??
    mergedDeviceRecord.presence?.heartbeatAt ??
    0;
  const deviceRecord = {
    ...mergedDeviceRecord,
    online,
    isOnline: online,
    lastSeen: mergedDeviceRecord.lastSeen ?? now,
    presence: {
      ...(mergedDeviceRecord.presence || {}),
      online,
      heartbeatAt,
      lastSeen: mergedDeviceRecord.presence?.lastSeen ?? mergedDeviceRecord.lastSeen ?? now,
    },
    ts: mergedDeviceRecord.ts ?? now,
  };
  await update(ref(db), sanitizeForRTDB({
    [`parents/${parentUid}/children/${deviceId}`]: deviceRecord,
    [`devices/${deviceId}`]: deviceRecord,
    [`devices/${c}/childId`]: childId,
    [`devices/${c}/deviceId`]: deviceId,
    [`devices/${c}/parentUid`]: parentUid,
    [`devices/${c}/pairingCode`]: c,
    [`devices/${c}/deviceModelName`]: deviceModelName,
    [`devices/${c}/status`]: "paired",
    [`devices/${c}/isPaired`]: true,
    [`devices/${c}/childUid`]: deviceRecord.childUid,
  }));
  return deviceRecord as any;
};

export const deleteChildDevice = async (
  codeOrId: string,
  childId?: string,
  parentUid?: string
) => {
  const user = await ensureAuthenticatedUser();
  const c = norm(codeOrId).replace(/^CHILD_|^DEV_/, "");
  const uid = parentUid || getSavedUid();
  if (!uid) return false;
  if (uid !== user.uid) throw new Error("Parent UID must match the authenticated user.");

  const removals: Promise<any>[] = [];
  if (childId) {
    removals.push(remove(ref(db, `parents/${uid}/children/${childId}`)));
    if (/^DEV_/.test(norm(childId))) removals.push(remove(pathRef(norm(childId))));
  }
  if (/^DEV_/.test(norm(codeOrId))) {
    removals.push(remove(ref(db, `parents/${uid}/children/${norm(codeOrId)}`)));
    removals.push(remove(pathRef(norm(codeOrId))));
  }
  if (c) {
    removals.push(remove(ref(db, `parents/${uid}/children/child_${c}`)));
    removals.push(remove(pathRef(c)));
  }

  try {
    const savedCodeSnap = await get(ref(db, `user_pairing_codes/${uid}`));
    if (savedCodeSnap.exists() && (!c || norm(savedCodeSnap.val()) === c)) {
      removals.push(remove(ref(db, `user_pairing_codes/${uid}`)));
    }
  } catch {}

  try {
    const snap = await get(ref(db, `parents/${uid}/children`));
    if (snap.exists()) {
      const childrenMap = snap.val() || {};
      Object.entries(childrenMap).forEach(([key, val]: [string, any]) => {
        const matchesCode = c && norm(val?.pairingCode || "") === c;
        const matchesId =
          (childId && key === childId) ||
          (codeOrId && (key === codeOrId || val?.deviceId === codeOrId));
        if (matchesCode || matchesId) {
          removals.push(remove(ref(db, `parents/${uid}/children/${key}`)));
        }
      });
    }
  } catch {}

  await Promise.allSettled(removals);
  return true;
};

export const handleResetConsoleData = async (parentUid: string) => {
  const user = await ensureAuthenticatedUser();
  if (parentUid !== user.uid) throw new Error("Parent UID must match the authenticated user.");
  return Promise.allSettled([
    remove(ref(db, `parents/${parentUid}/children`)),
    remove(ref(db, `user_pairing_codes/${parentUid}`)),
  ]);
};

export const subscribeToChildDevices = (
  parentUid: string,
  cb: (list: any[]) => void,
  onError?: (err: Error) => void
) =>
  subscribeAfterAuthentication(() => {
    const migratingKeys = new Set<string>();
    return onValue(
      ref(db, `parents/${parentUid}/children`),
      (snap) => {
        const val = snap.val();
        if (!val) {
          cb([]);
          return;
        }

        const entries = Object.entries(val) as [string, any][];
        entries.forEach(([key, device]) => {
          const deviceId = norm(device?.deviceId || "");
          if (!deviceId || key === deviceId || migratingKeys.has(key)) return;
          migratingKeys.add(key);
          void get(ref(db, `parents/${parentUid}/children/${deviceId}`)).then((stableSnap) => {
            const migrated = {
              ...device,
              ...(stableSnap.val() || {}),
              childId: deviceId,
              deviceId,
            };
            return update(ref(db), {
              [`parents/${parentUid}/children/${deviceId}`]: migrated,
              [`parents/${parentUid}/children/${key}`]: null,
            });
          }).catch((error) => {
            console.error("Child device record migration failed:", error);
          }).finally(() => migratingKeys.delete(key));
        });

        cb(entries.map(([key, device]) => {
          const deviceId = norm(device?.deviceId || device?.pairingCode || key);
          const record = { ...device, childId: deviceId, deviceId };
          return { ...record, isOnline: isDeviceLive(record) };
        }));
      },
      onError
    );
  });

export const subscribeToChildDeviceTelemetry = (
  code: string,
  cb: (data: any) => void,
  onError?: (err: Error) => void
) => {
  const c = norm(code);
  if (!c) return () => {};
  return subscribeAfterAuthentication(() => onValue(
    pathRef(c),
    (snap) => {
      const v = snap.val();
      cb(v ? { ...v, pairingCode: c, isOnline: isDeviceLive(v) } : null);
    },
    onError
  ));
};

export const subscribeToChildLocation = (
  code: string,
  cb: (loc: any) => void,
  onError?: (err: Error) => void
) => {
  const c = norm(code);
  if (!c) return () => {};
  return subscribeAfterAuthentication(() => onValue(
    pathRef(c, "location"),
    (snap) => {
      const v = snap.val();
      if (!v || typeof v !== "object") {
        cb(null);
        return;
      }
      const lat = Number(v.latitude ?? v.lat);
      const lng = Number(v.longitude ?? v.lng ?? v.lon);
      if (!Number.isFinite(lat) || !Number.isFinite(lng)) {
        cb(null);
        return;
      }
      const acc = Math.round(Number(v.accuracy ?? v.acc) || 10);
      cb({
        ...v,
        latitude: lat,
        longitude: lng,
        lat,
        lng,
        lon: lng,
        accuracy: acc,
        acc,
        timestamp: v.timestamp || v.updatedAt || v.ts || Date.now(),
        address: v.address || `${lat.toFixed(5)}°, ${lng.toFixed(5)}°`,
      });
    },
    onError
  ));
};

export const subscribeToChildCallLogs = (
  code: string,
  cb: (logs: any[]) => void,
  onError?: (err: Error) => void
) => {
  const c = norm(code);
  if (!c) return () => {};
  return subscribeAfterAuthentication(() => onValue(pathRef(c, "callLogs"), (snap) => cb(toList(snap.val())), onError));
};

export const subscribeToChildAppUsage = (
  code: string,
  cb: (apps: any[]) => void,
  onError?: (err: Error) => void
) => {
  const c = norm(code);
  if (!c) return () => {};
  return subscribeAfterAuthentication(() => onValue(pathRef(c, "appUsage"), (snap) => cb(toList(snap.val())), onError));
};

export const subscribeToChildNotifications = (
  code: string,
  cb: (notifs: any[]) => void,
  onError?: (err: Error) => void
) => {
  const c = norm(code);
  if (!c) return () => {};
  return subscribeAfterAuthentication(() => onValue(pathRef(c, "notifications"), (snap) => cb(toList(snap.val())), onError));
};

export const updateChildLocation = async (code: string, location: Record<string, any>) => {
  await ensureAuthenticatedUser();
  const c = norm(code);
  return c
    ? set(pathRef(c, "location"), { ...sanitizeForRTDB(location), updatedAt: Date.now() })
    : Promise.resolve();
};

export const updateChildAppUsage = async (code: string, appUsage: any) => {
  await ensureAuthenticatedUser();
  const c = norm(code);
  return c ? set(pathRef(c, "appUsage"), sanitizeForRTDB(appUsage)) : Promise.resolve();
};

export const updateChildCallLogs = async (code: string, callLogs: any) => {
  await ensureAuthenticatedUser();
  const c = norm(code);
  return c ? set(pathRef(c, "callLogs"), sanitizeForRTDB(callLogs)) : Promise.resolve();
};

export const updateChildNotifications = async (code: string, notifications: any) => {
  await ensureAuthenticatedUser();
  const c = norm(code);
  return c ? set(pathRef(c, "notifications"), sanitizeForRTDB(notifications)) : Promise.resolve();
};

export const pushChildNotification = async (
  code: string,
  notif: {
    appName: string;
    packageName?: string;
    title: string;
    text?: string;
    body?: string;
    message?: string;
    category?: 'messaging' | 'social' | 'education' | 'game' | 'system';
    timestamp?: number;
  }
) => {
  await ensureAuthenticatedUser();
  const c = norm(code);
  if (!c) return;
  const now = notif.timestamp || Date.now();
  const id = `notif_${now}_${Math.random().toString(36).slice(2, 6)}`;
  await set(pathRef(c, `notifications/${id}`), sanitizeForRTDB({
    id,
    appName: notif.appName || 'System',
    packageName: notif.packageName || '',
    title: notif.title || '',
    text: notif.text ?? notif.body ?? notif.message ?? '',
    category: notif.category || 'system',
    timestamp: now,
  }));
};

export {
  pushAppUsageEntry,
  watchAppUsage,
  clearAppUsage,
  type AppUsageEntry,
  type AppUsageInput,
} from "./appUsagePipeline";


