import {
  NativeEventEmitter,
  NativeModules,
  Platform,
  EmitterSubscription,
} from 'react-native';
import {
  AccountabilityConfig,
  AccountabilityStatus,
  ActivityLogEntry,
  AppCompatibilityRecord,
  AppUpdateInfo,
  CoolOffConfig,
  DebounceTestResult,
  DebugPreviewResponse,
  DnsFilterConfigInput,
  DnsFilterStatus,
  DoomscrollConfig,
  DoomscrollLiveStatus,
  EnableAccountabilityResult,
  EvalSampleMetadata,
  FullEvaluationReport,
  InstalledApp,
  ManagedDeviceStatus,
  MonitoringStatus,
  ProtectionActivitySummary,
  ScreenGuardEvent,
  SingleSampleEvalResult,
  UpdateInstallOutcome,
  UserPreferences,
} from '../types/screenguard';

interface ScreenGuardNativeModuleSpec {
  isAccessibilityPermissionEnabled(): Promise<boolean>;
  openAccessibilitySettings(): Promise<boolean>;
  isBatteryOptimizationIgnored(): Promise<boolean>;
  requestIgnoreBatteryOptimizations(): Promise<boolean>;
  openAutostartSettings(): Promise<boolean>;
  canDrawOverlays(): Promise<boolean>;
  openOverlaySettings(): Promise<boolean>;
  openFullScreenIntentSettings(): Promise<boolean>;
  openNotificationSettings(): Promise<boolean>;
  openUsageAccessSettings(): Promise<boolean>;
  openVpnSettings(): Promise<boolean>;
  getProtectionSummary(): Promise<ProtectionActivitySummary>;
  dismissActiveOverlay(): Promise<ProtectionActivitySummary>;
  triggerOverlayTest(
    category: string,
    delayMs: number,
    autoHideDurationMs: number,
  ): Promise<ProtectionActivitySummary>;
  getMonitoringStatus(): Promise<MonitoringStatus>;
  setProtectionEnabled(enabled: boolean): Promise<MonitoringStatus>;
  getPreferences(): Promise<UserPreferences>;
  updatePreferences(prefsJson: string): Promise<UserPreferences>;
  getActivityLogs(limit: number): Promise<ActivityLogEntry[]>;
  clearActivityLogs(): Promise<boolean>;
  getInstalledApps(): Promise<InstalledApp[]>;
  getCompatibilityRecords(): Promise<AppCompatibilityRecord[]>;
  updateCompatibilityRecord(recordJson: string): Promise<AppCompatibilityRecord[]>;
  triggerManualScreenshot(
    delayMs: number,
    holdInMemoryPreview: boolean,
  ): Promise<DebugPreviewResponse>;
  getInMemoryDebugPreview(): Promise<DebugPreviewResponse>;
  clearInMemoryDebugPreview(): Promise<boolean>;
  runDebounceStressTest(
    burstCount: number,
    intervalMs: number,
  ): Promise<DebounceTestResult>;
  simulateServiceDisconnectionTest(): Promise<MonitoringStatus>;
  initializeModel(): Promise<MonitoringStatus>;
  getEvaluationSamples(): Promise<EvalSampleMetadata[]>;
  classifyEvaluationSample(sampleId: string): Promise<SingleSampleEvalResult>;
  runFullModelEvaluation(
    includeDelegateBenchmark: boolean,
  ): Promise<FullEvaluationReport>;
  getAccountabilityStatus(): Promise<AccountabilityStatus>;
  enableAccountability(configJson: string): Promise<EnableAccountabilityResult>;
  requestAccountabilityDeactivation(): Promise<AccountabilityStatus>;
  cancelAccountabilityDeactivation(): Promise<AccountabilityStatus>;
  confirmAccountabilityDeactivation(
    secretInput: string,
  ): Promise<AccountabilityStatus>;
  setAccountabilityPin(pin: string): Promise<AccountabilityStatus>;
  isDeviceAdminActive(): Promise<boolean>;
  requestDeviceAdminActivation(): Promise<boolean>;
  openDeviceAdminSettings(): Promise<boolean>;
  requestDeviceAdminDeactivation(): Promise<boolean>;
  lockDeviceViaAdmin(): Promise<boolean>;
  getManagedDeviceStatus(): Promise<ManagedDeviceStatus>;
  applyDeviceOwnerProtection(): Promise<AccountabilityStatus>;
  clearDeviceOwnerProtection(): Promise<AccountabilityStatus>;
  removeDeviceOwner(): Promise<AccountabilityStatus>;
  getDnsFilterStatus(): Promise<DnsFilterStatus>;
  requestDnsFilterPermission(): Promise<boolean>;
  startDnsFilter(): Promise<DnsFilterStatus>;
  stopDnsFilter(): Promise<DnsFilterStatus>;
  updateDnsFilterConfig(configJson: string): Promise<DnsFilterStatus>;
  checkForAppUpdate(): Promise<AppUpdateInfo>;
  downloadAndInstallUpdate(
    downloadUrl: string,
    assetName: string,
  ): Promise<UpdateInstallOutcome>;
  canRequestPackageInstalls(): Promise<boolean>;
  openInstallUnknownAppsSettings(): Promise<boolean>;
  getCoolOffConfig(): Promise<CoolOffConfig>;
  updateCoolOffConfig(patchJson: string): Promise<CoolOffConfig>;
  openCoolOffRoom(durationMinutes: number): Promise<boolean>;
  openPauseUnlockCoolOffGate(purpose: string): Promise<boolean>;
  getDoomscrollConfig(): Promise<DoomscrollConfig>;
  updateDoomscrollConfig(patchJson: string): Promise<DoomscrollConfig>;
  getDoomscrollStatus(): Promise<DoomscrollLiveStatus>;
  getCustomBlockedPages(): Promise<string[]>;
  addCustomBlockedPage(entry: string): Promise<string[]>;
  removeCustomBlockedPage(entry: string): Promise<string[]>;
  addListener(eventName: string): void;
  removeListeners(count: number): void;
}

const RawModule = NativeModules.ScreenGuardModule as
  | ScreenGuardNativeModuleSpec
  | undefined;

const EVENT_CHANNEL = 'ScreenGuardNativeEvent';

let eventEmitter: NativeEventEmitter | null = null;
if (Platform.OS === 'android' && RawModule) {
  eventEmitter = new NativeEventEmitter(NativeModules.ScreenGuardModule);
}

export const DEFAULT_PREFERENCES: UserPreferences = {
  protectionEnabled: true,
  excludedPackages: [
    'com.android.systemui',
    'com.google.android.inputmethod.latin',
    'com.samsung.android.honeyboard',
  ],
  samplingIntervalMs: 1020,
  debounceDelayMs: 65,
  preferWindowCapture: true,
  confidenceThreshold: 0.55,
  confirmationFramesRequired: 1,
  interventionBehavior: 'PROTECTIVE_OVERLAY',
  sensitivityMode: 'STRICT',
  interveneOnSuggestiveInStrict: true,
  allowManualDismiss: false,
  dismissCooldownSeconds: 0,
  mockClassifierProfile: 'DETERMINISTIC_SAFE',
  allowSelfPackageInDiagnostics: true,
};

export const DEFAULT_PROTECTION_SUMMARY: ProtectionActivitySummary = {
  overlayState: 'HIDDEN',
  overlayVisible: false,
  activeProtectedPackage: 'None',
  activeProtectedAppLabel: 'None',
  activeTriggerCategory: 'NONE',
  activeConfidence: 0,
  sensitivityMode: 'STRICT',
  totalProtectionEvents: 0,
  protectedAppsCount: 0,
  protectedPackageNames: [],
  totalDismissals: 0,
  totalReturnToSafetyClicks: 0,
  totalAutoRecoveries: 0,
  cooldownRemainingMs: 0,
  lastOverlayError: 'NONE',
};

export const DEFAULT_STATUS: MonitoringStatus = {
  accessibilityPermissionGranted: false,
  overlayPermissionGranted: false,
  serviceConnected: false,
  protectionEnabled: true,
  monitoringActive: false,
  sensitivityMode: 'STRICT',
  protectionSummary: DEFAULT_PROTECTION_SUMMARY,
  currentForegroundPackage: 'None',
  currentForegroundAppLabel: 'No active window',
  currentWindowId: -1,
  androidSdkInt: typeof Platform.Version === 'number' ? Platform.Version : 36,
  androidRelease: '16',
  deviceModel: 'Android Device',
  supportsTakeScreenshot: true,
  supportsTakeScreenshotOfWindow: true,
  lastScreenshotStatus: 'IDLE',
  lastScreenshotTimestamp: 0,
  lastScreenshotWidth: 0,
  lastScreenshotHeight: 0,
  lastScreenshotDurationMs: 0,
  lastScreenshotMethod: 'NONE',
  lastScreenshotErrorCode: 'NONE',
  totalScreenshotsCaptured: 0,
  totalScreenshotFailures: 0,
  totalDetections: 0,
  totalConfirmedInterventions: 0,
  modelLoaded: false,
  modelId: 'nsfw-mobilenet-v2-140-224',
  modelVersion: '1.2.0-litert-fp32 (GantMan/nsfw_model MobileNetV2 1.4)',
  modelSizeBytes: 17251928,
  modelInitDurationMs: 0,
  activeDelegate: 'CPU_XNNPACK_4T',
  inputTensorSpec: '[1, 224, 224, 3] FLOAT32 RGB [0.0..1.0]',
  outputTensorSpec: '[1, 5] FLOAT32 (drawings, hentai, neutral, porn, sexy)',
  temporalState: 'SAFE_STABLE',
  smoothedExplicitScore: 0,
  smoothedNudityScore: 0,
  smoothedSafeScore: 1,
  totalFramesClassified: 0,
  explicitDetections: 0,
  nudityDetections: 0,
  suggestiveDetections: 0,
  nonExplicitDetections: 0,
  safeClassifications: 0,
  uncertainClassifications: 0,
  duplicateFramesSkipped: 0,
  obsoleteFramesDropped: 0,
  latestClassification: null,
  bufferDiagnostics: {
    hardwareBuffersAllocated: 0,
    hardwareBuffersClosed: 0,
    bitmapsAllocated: 0,
    bitmapsRecycled: 0,
    activeInMemoryBuffers: 0,
    hasInMemoryDebugPreview: false,
    lastCaptureMethod: 'NONE',
    lastErrorCode: 'NONE',
    lastOriginalWidth: 0,
    lastOriginalHeight: 0,
    lastProcessedWidth: 0,
    lastProcessedHeight: 0,
    lastCaptureDurationMs: 0,
    lastClassificationDurationMs: 0,
    debounceEventsReceived: 0,
    debounceEventsAccepted: 0,
    debounceEventsSuppressed: 0,
    serviceDisconnectCount: 0,
    serviceReconnectCount: 0,
  },
};

export const DEFAULT_ACCOUNTABILITY_STATUS: AccountabilityStatus = {
  active: false,
  lockForLife: false,
  coolOffGateUnlocked: false,
  coolOffGateRemainingMs: 0,
  mode: 'OFF',
  durationType: 'NONE',
  commitmentDays: 0,
  commitmentDurationMs: 0,
  startedAtMs: 0,
  endsAtMs: 0,
  remainingMs: 0,
  expired: false,
  pinConfigured: false,
  coolingOffMinutes: 10,
  deactivationRequested: false,
  deactivationEligibleAtMs: 0,
  coolingOffRemainingMs: 0,
  recoveryCodeHint: '',
  clockTrusted: true,
  clockRollbackDetected: false,
  timingNote: 'No active commitment.',
  deviceAdminActive: false,
  deviceAdminComponent: '',
  deviceOwnerActive: false,
  profileOwnerActive: false,
  managedUninstallPolicyActive: false,
  forceStopBlocked: false,
  safeBootBlocked: false,
  adbProvisionCommand:
    'adb shell dpm set-device-owner com.paulfruitful.screenguard/.admin.ScreenGuardDeviceAdminReceiver',
  technicalEnforcement: 'NONE',
  uninstallEnforcementActive: false,
  enforcementSummary:
    'No Android enforcement is active. Uninstall Protection is an accountability commitment only; Android Settings and uninstall remain fully available.',
  lastEvent: 'NONE',
  lastEventTimestampMs: 0,
};

export const DEFAULT_DNS_FILTER_STATUS: DnsFilterStatus = {
  active: false,
  prepared: false,
  alwaysOnEnabled: false,
  lockdownEnabled: false,
  profile: 'CLOUDFLARE_FAMILY',
  profileLabel: 'Cloudflare Family (1.1.1.3 / 1.0.0.3)',
  upstream: '1.1.1.3',
  customDomains: [],
  customDomainCount: 0,
  whitelistedDomains: [],
  whitelistedDomainCount: 0,
  useStarterList: true,
  blockedQueries: 0,
  allowedQueries: 0,
  failedQueries: 0,
  lastEvent: 'NONE',
  lastEventTimestampMs: 0,
  note:
    'Local DNS filter only: DNS queries go through this app with automatic primary/backup failover. Whitelisted sites resolve directly through unfiltered DNS so legitimate sites stay accessible.',
};

export const DEFAULT_COMPATIBILITY_TARGETS: AppCompatibilityRecord[] = [
  {
    packageName: 'com.android.settings',
    displayName: 'Android Settings',
    category: 'System Settings',
    outcome: 'UNTESTED',
    lastTestedAt: null,
    captureMethod: 'N/A',
    resolution: 'N/A',
    durationMs: 0,
    errorCode: 'NONE',
    notes: 'Standard system activities allow accessibility capture; credential/PIN subscreens enforce FLAG_SECURE.',
  },
  {
    packageName: 'com.android.chrome',
    displayName: 'Google Chrome',
    category: 'Browser',
    outcome: 'UNTESTED',
    lastTestedAt: null,
    captureMethod: 'N/A',
    resolution: 'N/A',
    durationMs: 0,
    errorCode: 'NONE',
    notes: 'Normal tabs support takeScreenshotOfWindow/takeScreenshot; Incognito tabs enforce FLAG_SECURE by default.',
  },
  {
    packageName: 'com.google.android.youtube',
    displayName: 'YouTube',
    category: 'Video Streaming',
    outcome: 'UNTESTED',
    lastTestedAt: null,
    captureMethod: 'N/A',
    resolution: 'N/A',
    durationMs: 0,
    errorCode: 'NONE',
    notes: 'Standard feeds and video players are capturable; DRM-protected Movies/TV purchases block surface capture.',
  },
  {
    packageName: 'com.instagram.android',
    displayName: 'Instagram',
    category: 'Social Media',
    outcome: 'UNTESTED',
    lastTestedAt: null,
    captureMethod: 'N/A',
    resolution: 'N/A',
    durationMs: 0,
    errorCode: 'NONE',
    notes: 'Feed, Reels, and Stories windows are capturable; disappearing direct media may use FLAG_SECURE.',
  },
  {
    packageName: 'com.zhiliaoapp.musically',
    displayName: 'TikTok',
    category: 'Short Video',
    outcome: 'UNTESTED',
    lastTestedAt: null,
    captureMethod: 'N/A',
    resolution: 'N/A',
    durationMs: 0,
    errorCode: 'NONE',
    notes: 'Hardware-accelerated video surface composited into window buffer on Android 11+.',
  },
  {
    packageName: 'com.twitter.android',
    displayName: 'X (Twitter)',
    category: 'Social Media',
    outcome: 'UNTESTED',
    lastTestedAt: null,
    captureMethod: 'N/A',
    resolution: 'N/A',
    durationMs: 0,
    errorCode: 'NONE',
    notes: 'Timeline, media lightbox, and video player windows support window capture and full-screen protective overlay.',
  },
  {
    packageName: 'com.facebook.katana',
    displayName: 'Facebook',
    category: 'Social Media',
    outcome: 'UNTESTED',
    lastTestedAt: null,
    captureMethod: 'N/A',
    resolution: 'N/A',
    durationMs: 0,
    errorCode: 'NONE',
    notes: 'Feed, Reels, and Watch surfaces support accessibility window capture and full-screen protective overlay.',
  },
  {
    packageName: 'com.sec.android.app.launcher',
    displayName: 'Home Screen (One UI / System Launcher)',
    category: 'Launcher',
    outcome: 'UNTESTED',
    lastTestedAt: null,
    captureMethod: 'N/A',
    resolution: 'N/A',
    durationMs: 0,
    errorCode: 'NONE',
    notes: 'Home screen workspace and app drawer windows.',
  },
];

function ensureNativeModule(): ScreenGuardNativeModuleSpec {
  if (!RawModule) {
    throw new Error(
      'ScreenGuardModule native bridge is unavailable. Ensure the Android native build is installed.',
    );
  }
  return RawModule;
}

function normalizeDnsStatus(raw: DnsFilterStatus): DnsFilterStatus {
  const domains = Array.isArray(raw?.customDomains) ? raw.customDomains : [];
  const whitelisted = Array.isArray(raw?.whitelistedDomains)
    ? raw.whitelistedDomains
    : [];
  return {
    ...DEFAULT_DNS_FILTER_STATUS,
    ...raw,
    customDomains: domains,
    customDomainCount:
      typeof raw?.customDomainCount === 'number'
        ? raw.customDomainCount
        : domains.length,
    whitelistedDomains: whitelisted,
    whitelistedDomainCount:
      typeof raw?.whitelistedDomainCount === 'number'
        ? raw.whitelistedDomainCount
        : whitelisted.length,
  };
}

export const ScreenGuardNative = {
  isAvailable(): boolean {
    return Boolean(RawModule);
  },

  async isAccessibilityPermissionEnabled(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.isAccessibilityPermissionEnabled();
  },

  async openAccessibilitySettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openAccessibilitySettings();
  },

  async requestIgnoreBatteryOptimizations(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.requestIgnoreBatteryOptimizations();
  },

  async openAutostartSettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openAutostartSettings();
  },

  async canDrawOverlays(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.canDrawOverlays();
  },

  async openOverlaySettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openOverlaySettings();
  },

  async openFullScreenIntentSettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openFullScreenIntentSettings();
  },

  async openNotificationSettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openNotificationSettings();
  },

  async openUsageAccessSettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openUsageAccessSettings();
  },

  async openVpnSettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openVpnSettings();
  },

  async getProtectionSummary(): Promise<ProtectionActivitySummary> {
    const mod = ensureNativeModule();
    return mod.getProtectionSummary();
  },

  async dismissActiveOverlay(): Promise<ProtectionActivitySummary> {
    const mod = ensureNativeModule();
    return mod.dismissActiveOverlay();
  },

  async triggerOverlayTest(
    category = 'EXPLICIT',
    delayMs = 0,
    autoHideDurationMs = 0,
  ): Promise<ProtectionActivitySummary> {
    const mod = ensureNativeModule();
    return mod.triggerOverlayTest(category, delayMs, autoHideDurationMs);
  },

  async getMonitoringStatus(): Promise<MonitoringStatus> {
    const mod = ensureNativeModule();
    return mod.getMonitoringStatus();
  },

  async setProtectionEnabled(enabled: boolean): Promise<MonitoringStatus> {
    const mod = ensureNativeModule();
    return mod.setProtectionEnabled(enabled);
  },

  async getPreferences(): Promise<UserPreferences> {
    const mod = ensureNativeModule();
    return mod.getPreferences();
  },

  async updatePreferences(
    partial: Partial<UserPreferences>,
  ): Promise<UserPreferences> {
    const mod = ensureNativeModule();
    return mod.updatePreferences(JSON.stringify(partial));
  },

  async getActivityLogs(limit = 120): Promise<ActivityLogEntry[]> {
    const mod = ensureNativeModule();
    return mod.getActivityLogs(limit);
  },

  async clearActivityLogs(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.clearActivityLogs();
  },

  async getInstalledApps(): Promise<InstalledApp[]> {
    const mod = ensureNativeModule();
    const apps = await mod.getInstalledApps();
    return Array.isArray(apps) ? apps : [];
  },

  async getCompatibilityRecords(): Promise<AppCompatibilityRecord[]> {
    const mod = ensureNativeModule();
    return mod.getCompatibilityRecords();
  },

  async updateCompatibilityRecord(
    record: AppCompatibilityRecord,
  ): Promise<AppCompatibilityRecord[]> {
    const mod = ensureNativeModule();
    return mod.updateCompatibilityRecord(JSON.stringify(record));
  },

  async triggerManualScreenshot(
    delayMs = 0,
    holdInMemoryPreview = false,
  ): Promise<DebugPreviewResponse> {
    const mod = ensureNativeModule();
    return mod.triggerManualScreenshot(delayMs, holdInMemoryPreview);
  },

  async getInMemoryDebugPreview(): Promise<DebugPreviewResponse> {
    const mod = ensureNativeModule();
    return mod.getInMemoryDebugPreview();
  },

  async clearInMemoryDebugPreview(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.clearInMemoryDebugPreview();
  },

  async runDebounceStressTest(
    burstCount = 25,
    intervalMs = 20,
  ): Promise<DebounceTestResult> {
    const mod = ensureNativeModule();
    return mod.runDebounceStressTest(burstCount, intervalMs);
  },

  async simulateServiceDisconnectionTest(): Promise<MonitoringStatus> {
    const mod = ensureNativeModule();
    return mod.simulateServiceDisconnectionTest();
  },

  async initializeModel(): Promise<MonitoringStatus> {
    const mod = ensureNativeModule();
    return mod.initializeModel();
  },

  async getEvaluationSamples(): Promise<EvalSampleMetadata[]> {
    const mod = ensureNativeModule();
    return mod.getEvaluationSamples();
  },

  async classifyEvaluationSample(
    sampleId: string,
  ): Promise<SingleSampleEvalResult> {
    const mod = ensureNativeModule();
    return mod.classifyEvaluationSample(sampleId);
  },

  async runFullModelEvaluation(
    includeDelegateBenchmark = true,
  ): Promise<FullEvaluationReport> {
    const mod = ensureNativeModule();
    return mod.runFullModelEvaluation(includeDelegateBenchmark);
  },

  async getAccountabilityStatus(): Promise<AccountabilityStatus> {
    const mod = ensureNativeModule();
    return mod.getAccountabilityStatus();
  },

  async enableAccountability(
    config: AccountabilityConfig,
  ): Promise<EnableAccountabilityResult> {
    const mod = ensureNativeModule();
    return mod.enableAccountability(JSON.stringify(config));
  },

  async requestAccountabilityDeactivation(): Promise<AccountabilityStatus> {
    const mod = ensureNativeModule();
    return mod.requestAccountabilityDeactivation();
  },

  async cancelAccountabilityDeactivation(): Promise<AccountabilityStatus> {
    const mod = ensureNativeModule();
    return mod.cancelAccountabilityDeactivation();
  },

  async confirmAccountabilityDeactivation(
    secretInput: string,
  ): Promise<AccountabilityStatus> {
    const mod = ensureNativeModule();
    return mod.confirmAccountabilityDeactivation(secretInput);
  },

  async setAccountabilityPin(pin: string): Promise<AccountabilityStatus> {
    const mod = ensureNativeModule();
    return mod.setAccountabilityPin(pin);
  },

  async isDeviceAdminActive(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.isDeviceAdminActive();
  },

  async requestDeviceAdminActivation(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.requestDeviceAdminActivation();
  },

  async openDeviceAdminSettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openDeviceAdminSettings();
  },

  async requestDeviceAdminDeactivation(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.requestDeviceAdminDeactivation();
  },

  async lockDeviceViaAdmin(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.lockDeviceViaAdmin();
  },

  async getManagedDeviceStatus(): Promise<ManagedDeviceStatus> {
    const mod = ensureNativeModule();
    return mod.getManagedDeviceStatus();
  },

  async applyDeviceOwnerProtection(): Promise<AccountabilityStatus> {
    const mod = ensureNativeModule();
    return mod.applyDeviceOwnerProtection();
  },

  async clearDeviceOwnerProtection(): Promise<AccountabilityStatus> {
    const mod = ensureNativeModule();
    return mod.clearDeviceOwnerProtection();
  },

  async removeDeviceOwner(): Promise<AccountabilityStatus> {
    const mod = ensureNativeModule();
    return mod.removeDeviceOwner();
  },

  async getDnsFilterStatus(): Promise<DnsFilterStatus> {
    const mod = ensureNativeModule();
    return normalizeDnsStatus(await mod.getDnsFilterStatus());
  },

  async requestDnsFilterPermission(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.requestDnsFilterPermission();
  },

  async startDnsFilter(): Promise<DnsFilterStatus> {
    const mod = ensureNativeModule();
    return normalizeDnsStatus(await mod.startDnsFilter());
  },

  async stopDnsFilter(): Promise<DnsFilterStatus> {
    const mod = ensureNativeModule();
    return normalizeDnsStatus(await mod.stopDnsFilter());
  },

  async updateDnsFilterConfig(
    config: DnsFilterConfigInput,
  ): Promise<DnsFilterStatus> {
    const mod = ensureNativeModule();
    return normalizeDnsStatus(await mod.updateDnsFilterConfig(JSON.stringify(config)));
  },

  async checkForAppUpdate(): Promise<AppUpdateInfo> {
    const mod = ensureNativeModule();
    return mod.checkForAppUpdate();
  },

  async downloadAndInstallUpdate(
    downloadUrl: string,
    assetName: string,
  ): Promise<UpdateInstallOutcome> {
    const mod = ensureNativeModule();
    return mod.downloadAndInstallUpdate(downloadUrl, assetName);
  },

  async canRequestPackageInstalls(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.canRequestPackageInstalls();
  },

  async openInstallUnknownAppsSettings(): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openInstallUnknownAppsSettings();
  },

  async getCoolOffConfig(): Promise<CoolOffConfig> {
    const mod = ensureNativeModule();
    return mod.getCoolOffConfig();
  },

  async updateCoolOffConfig(
    patch: Partial<CoolOffConfig>,
  ): Promise<CoolOffConfig> {
    const mod = ensureNativeModule();
    return mod.updateCoolOffConfig(JSON.stringify(patch));
  },

  async openCoolOffRoom(durationMinutes = 0): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openCoolOffRoom(durationMinutes);
  },

  async openPauseUnlockCoolOffGate(
    purpose: 'PAUSE_PROTECTION' | 'UNLOCK_PROTECTION' = 'PAUSE_PROTECTION',
  ): Promise<boolean> {
    const mod = ensureNativeModule();
    return mod.openPauseUnlockCoolOffGate(purpose);
  },

  async getDoomscrollConfig(): Promise<DoomscrollConfig> {
    const mod = ensureNativeModule();
    return mod.getDoomscrollConfig();
  },

  async updateDoomscrollConfig(
    patch: Partial<DoomscrollConfig>,
  ): Promise<DoomscrollConfig> {
    const mod = ensureNativeModule();
    return mod.updateDoomscrollConfig(JSON.stringify(patch));
  },

  async getDoomscrollStatus(): Promise<DoomscrollLiveStatus> {
    const mod = ensureNativeModule();
    return mod.getDoomscrollStatus();
  },

  async getCustomBlockedPages(): Promise<string[]> {
    const mod = ensureNativeModule();
    return mod.getCustomBlockedPages();
  },

  async addCustomBlockedPage(entry: string): Promise<string[]> {
    const mod = ensureNativeModule();
    return mod.addCustomBlockedPage(entry);
  },

  async removeCustomBlockedPage(entry: string): Promise<string[]> {
    const mod = ensureNativeModule();
    return mod.removeCustomBlockedPage(entry);
  },

  subscribeToEvents(listener: (event: ScreenGuardEvent) => void): () => void {
    if (!eventEmitter) {
      return () => {};
    }
    const sub: EmitterSubscription = eventEmitter.addListener(
      EVENT_CHANNEL,
      (rawEvent: unknown) => {
        if (rawEvent && typeof rawEvent === 'object' && 'type' in rawEvent) {
          listener(rawEvent as ScreenGuardEvent);
        }
      },
    );
    return () => {
      sub.remove();
    };
  },
};
