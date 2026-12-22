import React, {useState} from 'react';
import {
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  View,
} from 'react-native';
import {ShieldCheckIcon} from '../components/AppIcons';
import {colors, radius, spacing} from '../theme/theme';
import {
  AccountabilityConfig,
  AccountabilityStatus,
  DnsFilterStatus,
  EnableAccountabilityResult,
} from '../types/screenguard';

interface Props {
  status: AccountabilityStatus;
  dnsFilterStatus?: DnsFilterStatus;
  onEnable: (
    config: AccountabilityConfig,
  ) => Promise<EnableAccountabilityResult | null>;
  onConfirmDeactivation: (
    secret: string,
  ) => Promise<AccountabilityStatus | null>;
  onOpenCoolOffGate: () => Promise<boolean>;
  onActivateAdmin: () => Promise<boolean>;
  onOpenAdminSettings: () => void;
  onDeactivateAdmin: () => Promise<boolean>;
  onApplyDeviceOwnerProtection: () => Promise<AccountabilityStatus | null>;
  onClearDeviceOwnerProtection: () => Promise<AccountabilityStatus | null>;
  onRemoveDeviceOwner: () => Promise<AccountabilityStatus | null>;
  onOpenVpnSettings?: () => Promise<boolean>;
  onRefresh: () => void;
}

function GuardItem({active, label}: {active: boolean; label: string}) {
  return (
    <View style={styles.guardRow}>
      <View
        style={[
          styles.guardDot,
          active ? styles.guardDotOn : styles.guardDotOff,
        ]}>
        <Text style={styles.guardDotText}>{active ? '✓' : '•'}</Text>
      </View>
      <Text style={styles.guardLabel}>{label}</Text>
    </View>
  );
}

export function UninstallProtectionScreen({
  status,
  dnsFilterStatus,
  onEnable,
  onConfirmDeactivation,
  onOpenCoolOffGate,
  onActivateAdmin,
  onOpenAdminSettings,
  onDeactivateAdmin,
  onApplyDeviceOwnerProtection,
  onClearDeviceOwnerProtection,
  onRemoveDeviceOwner,
  onOpenVpnSettings,
  onRefresh,
}: Props) {
  const [lockMode, setLockMode] = useState<'PIN' | 'LIFE'>('PIN');
  const [confirmLifeChecked, setConfirmLifeChecked] = useState(false);
  const [pinInput, setPinInput] = useState('');
  const [pinConfirm, setPinConfirm] = useState('');
  const [unlockInput, setUnlockInput] = useState('');
  const [savedCode, setSavedCode] = useState<string | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const isLocked = status.active;
  const isLockedForLife = Boolean(status.active && status.lockForLife);
  const coolOffGateUnlocked = Boolean(status.coolOffGateUnlocked);
  const isAdminActive = status.deviceAdminActive;
  const isDeviceOwner = Boolean(status.deviceOwnerActive);
  const isForceStopBlocked = Boolean(status.forceStopBlocked);
  const isUninstallBlocked = Boolean(status.managedUninstallPolicyActive);
  const isSafeBootBlocked = Boolean(status.safeBootBlocked);
  const isAlwaysOnVpn = Boolean(dnsFilterStatus?.alwaysOnEnabled);
  const isVpnLockdown = Boolean(dnsFilterStatus?.lockdownEnabled);
  const adbCmd =
    status.adbProvisionCommand ||
    'adb shell dpm set-device-owner com.paulfruitful.screenguard/.admin.ScreenGuardDeviceAdminReceiver';

  const runAction = async <T,>(action: () => Promise<T>): Promise<T | null> => {
    setBusy(true);
    setFormError(null);
    try {
      return await action();
    } catch (err: unknown) {
      setFormError(err instanceof Error ? err.message : 'Action failed.');
      return null;
    } finally {
      setBusy(false);
    }
  };

  const handleEnableLock = async () => {
    if (lockMode === 'LIFE') {
      if (!confirmLifeChecked) {
        setFormError(
          'Confirm that you understand Lock for Life uses an unrecoverable random password.',
        );
        return;
      }
      const result = await runAction(() =>
        onEnable({
          durationType: 'LOCK_FOR_LIFE',
          customDays: 36500,
          pin: '',
          coolingOffMinutes: 0,
          lockForLife: true,
        }),
      );
      if (result) {
        setSavedCode(null);
        setConfirmLifeChecked(false);
        onRefresh();
        if (!isAdminActive) {
          await onActivateAdmin();
        }
      }
      return;
    }

    const trimmed = pinInput.trim();
    if (trimmed.length < 4 || !/^\d+$/.test(trimmed)) {
      setFormError('Enter a 4–8 digit Lock PIN.');
      return;
    }
    if (trimmed !== pinConfirm.trim()) {
      setFormError('PIN entries do not match.');
      return;
    }

    const result = await runAction(() =>
      onEnable({
        durationType: 'CUSTOM',
        customDays: 365,
        pin: trimmed,
        coolingOffMinutes: 0,
        lockForLife: false,
      }),
    );

    if (result) {
      setSavedCode(result.recoveryCode);
      setPinInput('');
      setPinConfirm('');
      onRefresh();
      if (!isAdminActive) {
        await onActivateAdmin();
      }
    }
  };

  const handleUnlock = async () => {
    if (isLockedForLife) {
      setFormError('Lock for Life cannot be unlocked.');
      return;
    }
    if (!coolOffGateUnlocked) {
      await runAction(() => onOpenCoolOffGate());
      return;
    }
    const trimmed = unlockInput.trim();
    if (!trimmed) {
      setFormError('Enter your Lock PIN or recovery code.');
      return;
    }
    const result = await runAction(() => onConfirmDeactivation(trimmed));
    if (result) {
      setUnlockInput('');
      setSavedCode(null);
      onRefresh();
    }
  };

  return (
    <ScrollView
      style={styles.container}
      contentContainerStyle={styles.content}
      keyboardShouldPersistTaps="handled"
      showsVerticalScrollIndicator={false}>
      <View style={styles.royalHeader}>
        <View style={styles.headerRow}>
          <ShieldCheckIcon size={26} color="#FFFFFF" />
          <View style={styles.headerTextWrap}>
            <Text style={styles.headerTitle}>Uninstall Protection</Text>
            <Text style={styles.headerSubtitle}>
              Lock pausing, DNS stop, and uninstall against relapse
            </Text>
          </View>
        </View>
      </View>

      <View style={styles.body}>
        {/* Main Protection Lock Card */}
        <View style={styles.card}>
          <View style={styles.statusHeader}>
            <Text style={styles.cardTitle}>Protection Lock</Text>
            <View
              style={[
                styles.statusBadge,
                isLocked ? styles.badgeLocked : styles.badgeUnlocked,
              ]}>
              <Text
                style={[
                  styles.statusBadgeText,
                  isLocked ? styles.badgeTextLocked : styles.badgeTextUnlocked,
                ]}>
                {isLockedForLife
                  ? 'LOCKED FOR LIFE'
                  : isLocked
                  ? 'LOCKED'
                  : 'OFF'}
              </Text>
            </View>
          </View>

          <GuardItem
            active={isLocked}
            label={
              isLockedForLife
                ? 'Visual protection permanently locked (random password)'
                : 'Visual protection cannot be paused without 5m Cool Room + PIN'
            }
          />
          <GuardItem
            active={isLocked}
            label={
              isLockedForLife
                ? 'DNS content filter permanently locked (random password)'
                : 'DNS content filter cannot be stopped without PIN'
            }
          />
          <GuardItem
            active={isAdminActive}
            label="Android Device Admin blocks quick uninstall & locks screen on permission tamper"
          />
          <GuardItem
            active={isLocked}
            label="Accessibility & Display Over Apps shortcuts locked (1-min reset grace when alerted)"
          />

          {!isLocked ? (
            <View style={styles.formSection}>
              <View style={styles.modeRow}>
                <Pressable
                  onPress={() => {
                    setLockMode('PIN');
                    setFormError(null);
                  }}
                  style={[
                    styles.modePill,
                    lockMode === 'PIN' && styles.modePillActive,
                  ]}>
                  <Text
                    style={[
                      styles.modePillText,
                      lockMode === 'PIN' && styles.modePillTextActive,
                    ]}>
                    PIN + 5m Cool Room
                  </Text>
                </Pressable>
                <Pressable
                  onPress={() => {
                    setLockMode('LIFE');
                    setFormError(null);
                  }}
                  style={[
                    styles.modePill,
                    lockMode === 'LIFE' && styles.modePillLifeActive,
                  ]}>
                  <Text
                    style={[
                      styles.modePillText,
                      lockMode === 'LIFE' && styles.modePillTextActive,
                    ]}>
                    Lock for Life
                  </Text>
                </Pressable>
              </View>

              {lockMode === 'LIFE' ? (
                <>
                  <View style={styles.lifeWarningBox}>
                    <Text style={styles.lifeWarningTitle}>
                      Unrecoverable Random Password
                    </Text>
                    <Text style={styles.lifeWarningText}>
                      Screen Guard will generate a random 24-character password
                      and discard it immediately. You will NOT be able to
                      unlock Uninstall Protection, Pause Protection, or stop the
                      DNS Filter during moments of temptation.
                    </Text>
                  </View>

                  <Pressable
                    onPress={() => setConfirmLifeChecked(prev => !prev)}
                    style={styles.confirmCheckRow}>
                    <View
                      style={[
                        styles.confirmBox,
                        confirmLifeChecked && styles.confirmBoxChecked,
                      ]}>
                      {confirmLifeChecked ? (
                        <Text style={styles.confirmBoxMark}>✓</Text>
                      ) : null}
                    </View>
                    <Text style={styles.confirmCheckLabel}>
                      I understand this random password is never shown and cannot
                      be recovered.
                    </Text>
                  </Pressable>

                  {formError ? (
                    <Text style={styles.errorText}>{formError}</Text>
                  ) : null}

                  <Pressable
                    disabled={busy}
                    onPress={handleEnableLock}
                    style={[styles.lifeButton, busy && styles.disabled]}>
                    <Text style={styles.primaryButtonText}>
                      Activate Lock for Life
                    </Text>
                  </Pressable>
                </>
              ) : (
                <>
                  <Text style={styles.tipText}>
                    Tip: For stronger relapse protection, let a trusted friend
                    choose this PIN. Unlocking also requires a 5-minute Cool-Off
                    Room wait.
                  </Text>

                  <Text style={styles.fieldLabel}>Lock PIN (4–8 digits)</Text>
                  <TextInput
                    value={pinInput}
                    onChangeText={setPinInput}
                    keyboardType="number-pad"
                    maxLength={8}
                    secureTextEntry
                    placeholder="Enter Lock PIN"
                    placeholderTextColor={colors.textMuted}
                    style={styles.textInput}
                  />

                  <Text style={styles.fieldLabel}>Confirm Lock PIN</Text>
                  <TextInput
                    value={pinConfirm}
                    onChangeText={setPinConfirm}
                    keyboardType="number-pad"
                    maxLength={8}
                    secureTextEntry
                    placeholder="Re-enter Lock PIN"
                    placeholderTextColor={colors.textMuted}
                    style={styles.textInput}
                  />

                  {formError ? (
                    <Text style={styles.errorText}>{formError}</Text>
                  ) : null}

                  <Pressable
                    disabled={busy}
                    onPress={handleEnableLock}
                    style={[styles.primaryButton, busy && styles.disabled]}>
                    <Text style={styles.primaryButtonText}>
                      Enable Uninstall Protection
                    </Text>
                  </Pressable>
                </>
              )}
            </View>
          ) : isLockedForLife ? (
            <View style={styles.formSection}>
              <View style={styles.lifeLockedBox}>
                <Text style={styles.lifeLockedTitle}>
                  Permanently Locked for Life
                </Text>
                <Text style={styles.lifeLockedText}>
                  Uninstall Protection, Pause Protection, and DNS Content Filter
                  are locked with a randomly generated unrecoverable password so
                  they cannot be turned off in a moment of temptation.
                </Text>
              </View>
            </View>
          ) : (
            <View style={styles.formSection}>
              {savedCode ? (
                <View style={styles.recoveryBox}>
                  <Text style={styles.recoveryTitle}>
                    Backup Recovery Code (shown once)
                  </Text>
                  <Text style={styles.recoveryCode}>{savedCode}</Text>
                  <Pressable
                    onPress={() => setSavedCode(null)}
                    style={styles.secondaryButton}>
                    <Text style={styles.secondaryButtonText}>
                      I saved this code
                    </Text>
                  </Pressable>
                </View>
              ) : null}

              <View
                style={[
                  styles.gateBox,
                  coolOffGateUnlocked && styles.gateBoxReady,
                ]}>
                <Text style={styles.gateTitle}>
                  {coolOffGateUnlocked
                    ? '✓ Step 1 Complete: 5-Minute Cool-Off Finished'
                    : 'Step 1: 5-Minute Cool-Off Room Required'}
                </Text>
                <Text style={styles.gateText}>
                  {coolOffGateUnlocked
                    ? 'You can now enter your Lock PIN or recovery code below to unlock.'
                    : 'To protect against moments of temptation, you must wait 5 minutes in the Cool-Off Room before unlocking.'}
                </Text>
                {!coolOffGateUnlocked ? (
                  <Pressable
                    disabled={busy}
                    onPress={() => void runAction(() => onOpenCoolOffGate())}
                    style={[styles.primaryButton, busy && styles.disabled]}>
                    <Text style={styles.primaryButtonText}>
                      Enter 5-Minute Cool-Off Room
                    </Text>
                  </Pressable>
                ) : null}
              </View>

              <Text style={styles.fieldLabel}>
                Step 2: Enter Lock PIN to unlock protection
              </Text>
              <TextInput
                value={unlockInput}
                onChangeText={setUnlockInput}
                secureTextEntry
                editable={coolOffGateUnlocked}
                placeholder={
                  coolOffGateUnlocked
                    ? 'Lock PIN or recovery code'
                    : 'Complete 5-minute Cool-Off Room first'
                }
                placeholderTextColor={colors.textMuted}
                style={[
                  styles.textInput,
                  !coolOffGateUnlocked && styles.disabled,
                ]}
              />

              {formError ? (
                <Text style={styles.errorText}>{formError}</Text>
              ) : null}

              <Pressable
                disabled={busy || !coolOffGateUnlocked}
                onPress={handleUnlock}
                style={[
                  styles.unlockButton,
                  (busy || !coolOffGateUnlocked) && styles.disabled,
                ]}>
                <Text style={styles.unlockButtonText}>Unlock Protection</Text>
              </Pressable>
            </View>
          )}
        </View>

        {/* Android Device Admin Card */}
        <View style={styles.card}>
          <View style={styles.statusHeader}>
            <Text style={styles.cardTitle}>Android Uninstall Guard</Text>
            <View
              style={[
                styles.statusBadge,
                isAdminActive ? styles.badgeLocked : styles.badgeUnlocked,
              ]}>
              <Text
                style={[
                  styles.statusBadgeText,
                  isAdminActive
                    ? styles.badgeTextLocked
                    : styles.badgeTextUnlocked,
                ]}>
                {isAdminActive ? 'ACTIVE' : 'NOT ENABLED'}
              </Text>
            </View>
          </View>

          <Text style={styles.bodyText}>
            {isAdminActive
              ? 'Device Administrator is active. Android blocks direct one-tap uninstallation of Screen Guard from the home screen, Play Store, and App Info.'
              : 'Activate Android Device Administrator so Screen Guard cannot be uninstalled with one tap during a moment of temptation.'}
          </Text>

          {!isAdminActive ? (
            <Pressable
              disabled={busy}
              onPress={() => void runAction(() => onActivateAdmin())}
              style={[styles.primaryButton, busy && styles.disabled]}>
              <Text style={styles.primaryButtonText}>
                Enable Device Admin Guard
              </Text>
            </Pressable>
          ) : !isLocked ? (
            <View style={styles.rowButtons}>
              <Pressable
                disabled={busy}
                onPress={() => void runAction(() => onDeactivateAdmin())}
                style={[styles.secondaryButton, {flex: 1}]}>
                <Text style={styles.secondaryButtonText}>
                  Remove Device Admin
                </Text>
              </Pressable>
              <Pressable
                onPress={onOpenAdminSettings}
                style={[styles.secondaryButton, {flex: 1}]}>
                <Text style={styles.secondaryButtonText}>Admin Settings</Text>
              </Pressable>
            </View>
          ) : (
            <Text style={styles.lockedHint}>
              Unlock protection with your PIN above before managing Device
              Admin.
            </Text>
          )}
        </View>

        {/* Settings Force-Stop Guard & Always-On VPN (Works without ADB) */}
        <View style={styles.card}>
          <View style={styles.statusHeader}>
            <Text style={styles.cardTitle}>Force-Stop & VPN Guard</Text>
            <View
              style={[
                styles.statusBadge,
                isLocked ? styles.badgeLocked : styles.badgeUnlocked,
              ]}>
              <Text
                style={[
                  styles.statusBadgeText,
                  isLocked ? styles.badgeTextLocked : styles.badgeTextUnlocked,
                ]}>
                {isLocked ? 'GUARDING' : 'LOCK OFF'}
              </Text>
            </View>
          </View>

          <GuardItem
            active={isLocked}
            label="Settings Force-Stop Guard: redirects out of Screen Guard App Info, Force Stop & Uninstall with a clear explanation card"
          />
          <GuardItem
            active={isAlwaysOnVpn}
            label="Always-on VPN: Android automatically keeps DNS Filter alive & restarts it on boot"
          />

          <Text style={styles.bodyText}>
            {isLocked
              ? 'While Protection Lock is ON, opening App Info → Screen Guard (Force Stop / Clear Data / Uninstall) or turning off Accessibility will redirect you away and explain why so you are never caught off guard. Unlock Protection Lock above first if you genuinely want to change Settings.'
              : 'Enable Protection Lock above to automatically guard Screen Guard’s App Info (Force Stop / Clear Data / Uninstall) and Accessibility settings.'}
          </Text>

          {isVpnLockdown ? (
            <Text style={styles.errorText}>
              Note: "Block connections without VPN" is currently ON. Because Screen Guard uses a DNS-only local VPN, turn "Block connections without VPN" OFF in Android VPN Settings if websites stop loading.
            </Text>
          ) : null}

          {onOpenVpnSettings ? (
            <View style={{marginTop: spacing.xs}}>
              <Pressable
                disabled={busy}
                onPress={() => void runAction(() => onOpenVpnSettings())}
                style={[styles.secondaryButton, busy && styles.disabled]}>
                <Text style={styles.secondaryButtonText}>
                  {isAlwaysOnVpn
                    ? 'Manage Always-On VPN Settings'
                    : 'Open Android VPN Settings (Enable Always-On VPN)'}
                </Text>
              </Pressable>
              <Text style={[styles.adbGuideStep, {marginTop: 6}]}>
                In Android VPN Settings, tap the gear icon next to Screen Guard DNS Filter and turn ON "Always-on VPN" (leave "Block connections without VPN" OFF so normal browsing stays fast).
              </Text>
            </View>
          ) : null}
        </View>

        {/* OS-Level Force-Stop & Uninstall Lock (Android Device Owner) */}
        <View style={styles.card}>
          <View style={styles.statusHeader}>
            <Text style={styles.cardTitle}>OS Force-Stop Lock</Text>
            <View
              style={[
                styles.statusBadge,
                isDeviceOwner && isForceStopBlocked
                  ? styles.badgeLocked
                  : styles.badgeUnlocked,
              ]}>
              <Text
                style={[
                  styles.statusBadgeText,
                  isDeviceOwner && isForceStopBlocked
                    ? styles.badgeTextLocked
                    : styles.badgeTextUnlocked,
                ]}>
                {isDeviceOwner && isForceStopBlocked
                  ? 'OS LOCKED'
                  : isDeviceOwner
                  ? 'READY'
                  : 'ADB SETUP'}
              </Text>
            </View>
          </View>

          <GuardItem
            active={isForceStopBlocked}
            label="Force Stop & Clear Data greyed out by Android OS"
          />
          <GuardItem
            active={isUninstallBlocked}
            label="Uninstall blocked by Android OS (updates still work)"
          />
          <GuardItem
            active={isSafeBootBlocked}
            label="Safe Mode reboot bypass blocked"
          />

          {isDeviceOwner ? (
            !isForceStopBlocked || !isUninstallBlocked ? (
              <Pressable
                disabled={busy}
                onPress={() => void runAction(() => onApplyDeviceOwnerProtection())}
                style={[styles.primaryButton, {marginTop: spacing.sm}, busy && styles.disabled]}>
                <Text style={styles.primaryButtonText}>
                  Enable OS Force-Stop & Uninstall Lock
                </Text>
              </Pressable>
            ) : !isLocked ? (
              <View style={[styles.rowButtons, {marginTop: spacing.sm}]}>
                <Pressable
                  disabled={busy}
                  onPress={() => void runAction(() => onClearDeviceOwnerProtection())}
                  style={[styles.secondaryButton, {flex: 1}]}>
                  <Text style={styles.secondaryButtonText}>
                    Suspend OS Lock
                  </Text>
                </Pressable>
                <Pressable
                  disabled={busy}
                  onPress={() => void runAction(() => onRemoveDeviceOwner())}
                  style={[styles.secondaryButton, {flex: 1}]}>
                  <Text style={styles.secondaryButtonText}>
                    Remove Device Owner
                  </Text>
                </Pressable>
              </View>
            ) : (
              <Text style={styles.lockedHint}>
                Force Stop, Clear Data, Safe Mode, and Uninstall are locked at
                the Android OS level while Protection Lock is active.
              </Text>
            )
          ) : (
            <View style={styles.adbGuideBox}>
              <Text style={styles.adbGuideTitle}>
                How to enable true OS-level Force Stop blocking:
              </Text>
              <Text style={styles.adbGuideStep}>
                1. Temporarily remove all accounts (Google/Xiaomi/WhatsApp) in
                Android Settings → Accounts.
              </Text>
              <Text style={styles.adbGuideStep}>
                2. Connect phone via USB and run this ADB command from your PC:
              </Text>
              <Text selectable style={styles.adbCommandText}>
                {adbCmd}
              </Text>
              <Text style={styles.adbGuideStep}>
                3. Sign back into your accounts immediately after — Force Stop
                and Uninstall are now greyed out by Android.
              </Text>
            </View>
          )}
        </View>
      </View>
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  container: {
    flex: 1,
    backgroundColor: colors.background,
  },
  content: {
    paddingBottom: spacing.xxl + 24,
  },
  royalHeader: {
    backgroundColor: colors.royalBlue,
    paddingHorizontal: spacing.lg,
    paddingTop: spacing.lg,
    paddingBottom: spacing.xl,
    borderBottomLeftRadius: radius.xl,
    borderBottomRightRadius: radius.xl,
  },
  headerRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.md,
  },
  headerTextWrap: {
    flex: 1,
  },
  headerTitle: {
    fontSize: 22,
    fontWeight: '800',
    color: '#FFFFFF',
  },
  headerSubtitle: {
    fontSize: 13,
    color: 'rgba(255,255,255,0.82)',
    marginTop: 2,
  },
  body: {
    padding: spacing.lg,
    gap: spacing.md,
  },
  card: {
    backgroundColor: colors.surface,
    borderRadius: radius.xl,
    padding: spacing.lg,
    elevation: 2,
  },
  statusHeader: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    marginBottom: spacing.md,
  },
  cardTitle: {
    fontSize: 17,
    fontWeight: '800',
    color: colors.textPrimary,
  },
  statusBadge: {
    paddingHorizontal: 10,
    paddingVertical: 4,
    borderRadius: radius.pill,
  },
  badgeLocked: {
    backgroundColor: colors.successSoft,
  },
  badgeUnlocked: {
    backgroundColor: colors.warningSoft,
  },
  statusBadgeText: {
    fontSize: 11.5,
    fontWeight: '800',
  },
  badgeTextLocked: {
    color: colors.success,
  },
  badgeTextUnlocked: {
    color: '#92400E',
  },
  guardRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: spacing.sm,
    marginBottom: 8,
  },
  guardDot: {
    width: 22,
    height: 22,
    borderRadius: 11,
    alignItems: 'center',
    justifyContent: 'center',
  },
  guardDotOn: {
    backgroundColor: colors.success,
  },
  guardDotOff: {
    backgroundColor: colors.borderStrong,
  },
  guardDotText: {
    color: '#FFFFFF',
    fontSize: 12,
    fontWeight: '800',
  },
  guardLabel: {
    flex: 1,
    fontSize: 13.5,
    color: colors.textPrimary,
    fontWeight: '600',
  },
  formSection: {
    marginTop: spacing.md,
    paddingTop: spacing.md,
    borderTopWidth: StyleSheet.hairlineWidth,
    borderTopColor: colors.border,
  },
  tipText: {
    fontSize: 12.5,
    lineHeight: 18,
    color: colors.textSecondary,
    backgroundColor: colors.surfaceSubtle,
    padding: spacing.sm + 2,
    borderRadius: radius.md,
    marginBottom: spacing.md,
  },
  fieldLabel: {
    fontSize: 13,
    fontWeight: '700',
    color: colors.textPrimary,
    marginBottom: 6,
    marginTop: spacing.xs,
  },
  textInput: {
    borderWidth: 1,
    borderColor: colors.borderStrong,
    borderRadius: radius.md,
    paddingHorizontal: spacing.md,
    paddingVertical: 11,
    fontSize: 15,
    color: colors.textPrimary,
    backgroundColor: colors.surface,
    marginBottom: spacing.sm,
  },
  bodyText: {
    fontSize: 13.5,
    lineHeight: 20,
    color: colors.textSecondary,
    marginBottom: spacing.md,
  },
  lockedHint: {
    fontSize: 12.5,
    color: colors.textMuted,
    fontWeight: '600',
  },
  errorText: {
    fontSize: 12.5,
    color: colors.danger,
    fontWeight: '700',
    marginBottom: spacing.sm,
  },
  primaryButton: {
    backgroundColor: colors.royalBlue,
    borderRadius: radius.pill,
    paddingVertical: 13,
    alignItems: 'center',
    marginTop: spacing.xs,
  },
  primaryButtonText: {
    color: '#FFFFFF',
    fontSize: 14.5,
    fontWeight: '800',
  },
  unlockButton: {
    backgroundColor: colors.surfaceSubtle,
    borderWidth: 1,
    borderColor: colors.borderStrong,
    borderRadius: radius.pill,
    paddingVertical: 12,
    alignItems: 'center',
    marginTop: spacing.xs,
  },
  unlockButtonText: {
    color: colors.textPrimary,
    fontSize: 14,
    fontWeight: '800',
  },
  secondaryButton: {
    backgroundColor: colors.surfaceSubtle,
    borderRadius: radius.pill,
    paddingVertical: 11,
    paddingHorizontal: spacing.md,
    alignItems: 'center',
  },
  secondaryButtonText: {
    color: colors.royalBlue,
    fontSize: 13,
    fontWeight: '700',
  },
  rowButtons: {
    flexDirection: 'row',
    gap: spacing.sm,
  },
  recoveryBox: {
    backgroundColor: colors.warningSoft,
    borderRadius: radius.md,
    padding: spacing.md,
    marginBottom: spacing.md,
    gap: spacing.xs,
  },
  recoveryTitle: {
    fontSize: 12.5,
    fontWeight: '800',
    color: '#92400E',
  },
  recoveryCode: {
    fontSize: 18,
    fontWeight: '900',
    letterSpacing: 1.5,
    color: colors.textPrimary,
    marginVertical: 4,
  },
  disabled: {
    opacity: 0.55,
  },
  modeRow: {
    flexDirection: 'row',
    gap: spacing.sm,
    marginBottom: spacing.md,
  },
  modePill: {
    flex: 1,
    paddingVertical: 10,
    paddingHorizontal: 10,
    borderRadius: radius.pill,
    borderWidth: 1,
    borderColor: colors.borderStrong,
    backgroundColor: colors.surfaceSubtle,
    alignItems: 'center',
  },
  modePillActive: {
    backgroundColor: colors.royalBlue,
    borderColor: colors.royalBlue,
  },
  modePillLifeActive: {
    backgroundColor: '#7F1D1D',
    borderColor: '#7F1D1D',
  },
  modePillText: {
    fontSize: 12.5,
    fontWeight: '700',
    color: colors.textSecondary,
  },
  modePillTextActive: {
    color: '#FFFFFF',
  },
  lifeWarningBox: {
    backgroundColor: '#FEF2F2',
    borderWidth: 1,
    borderColor: '#FECACA',
    borderRadius: radius.md,
    padding: spacing.md,
    marginBottom: spacing.md,
  },
  lifeWarningTitle: {
    fontSize: 13.5,
    fontWeight: '800',
    color: '#991B1B',
    marginBottom: 4,
  },
  lifeWarningText: {
    fontSize: 12.5,
    lineHeight: 18,
    color: '#7F1D1D',
  },
  confirmCheckRow: {
    flexDirection: 'row',
    alignItems: 'flex-start',
    gap: spacing.sm,
    marginBottom: spacing.md,
  },
  confirmBox: {
    width: 20,
    height: 20,
    borderRadius: 5,
    borderWidth: 2,
    borderColor: colors.borderStrong,
    alignItems: 'center',
    justifyContent: 'center',
    marginTop: 2,
  },
  confirmBoxChecked: {
    backgroundColor: '#7F1D1D',
    borderColor: '#7F1D1D',
  },
  confirmBoxMark: {
    color: '#FFFFFF',
    fontSize: 12,
    fontWeight: '800',
  },
  confirmCheckLabel: {
    flex: 1,
    fontSize: 12.5,
    lineHeight: 18,
    color: colors.textPrimary,
    fontWeight: '600',
  },
  lifeButton: {
    backgroundColor: '#7F1D1D',
    borderRadius: radius.pill,
    paddingVertical: 13,
    alignItems: 'center',
    marginTop: spacing.xs,
  },
  lifeLockedBox: {
    backgroundColor: colors.royalBlueHalo,
    borderRadius: radius.md,
    padding: spacing.md,
  },
  lifeLockedTitle: {
    fontSize: 14,
    fontWeight: '800',
    color: colors.royalBlue,
    marginBottom: 4,
  },
  lifeLockedText: {
    fontSize: 13,
    lineHeight: 19,
    color: colors.textPrimary,
  },
  gateBox: {
    backgroundColor: colors.warningSoft,
    borderRadius: radius.md,
    padding: spacing.md,
    marginBottom: spacing.md,
    gap: spacing.xs,
  },
  gateBoxReady: {
    backgroundColor: colors.successSoft,
  },
  gateTitle: {
    fontSize: 13,
    fontWeight: '800',
    color: colors.textPrimary,
  },
  gateText: {
    fontSize: 12.5,
    lineHeight: 18,
    color: colors.textSecondary,
    marginBottom: 4,
  },
  adbGuideBox: {
    marginTop: spacing.sm,
    backgroundColor: colors.background,
    borderRadius: radius.md,
    padding: spacing.md,
    gap: 6,
  },
  adbGuideTitle: {
    fontSize: 12.5,
    fontWeight: '800',
    color: colors.textPrimary,
  },
  adbGuideStep: {
    fontSize: 12,
    lineHeight: 17,
    color: colors.textSecondary,
  },
  adbCommandText: {
    fontSize: 11.5,
    lineHeight: 16,
    color: colors.royalBlue,
    backgroundColor: colors.surface,
    borderRadius: radius.sm,
    padding: spacing.sm,
    fontFamily: 'monospace',
  },
});
