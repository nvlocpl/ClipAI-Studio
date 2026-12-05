import { Capacitor, type PluginListenerHandle } from '@capacitor/core';
import { LiveUpdate } from '@capawesome/capacitor-live-update';
import { APP_WEB_VERSION } from '../constants/version';

export const DEFAULT_OTA_REPO_SLUG = 'nvlocpl/ClipAI-Studio';

export function buildOtaManifestUrl(repoSlug: string): string {
  const clean = (repoSlug || DEFAULT_OTA_REPO_SLUG).trim().replace(/^\/+|\/+$/g, '');
  return `https://raw.githubusercontent.com/${clean}/ota/version.json`;
}

export interface OtaManifest {
  version: string;
  url: string;
  checksum?: string;
  notes?: string;
  releasedAt?: string;
}

export type OtaStatus =
  | 'idle'
  | 'checking'
  | 'up-to-date'
  | 'downloading'
  | 'ready-to-apply'
  | 'error'
  | 'web-preview';

export interface OtaState {
  status: OtaStatus;
  currentVersion: string;
  remoteVersion?: string;
  releaseNotes?: string;
  progress?: number;
  message?: string;
}

let readyNotified = false;
let inFlightCheck: Promise<OtaState> | null = null;

export function compareSemver(a: string, b: string): number {
  const parse = (raw: string) =>
    raw
      .trim()
      .replace(/^v/i, '')
      .split('-')[0]
      .split('.')
      .map((part) => {
        const n = Number.parseInt(part, 10);
        return Number.isNaN(n) ? 0 : n;
      });
  const pa = parse(a);
  const pb = parse(b);
  const len = Math.max(pa.length, pb.length, 3);
  for (let i = 0; i < len; i++) {
    const va = pa[i] ?? 0;
    const vb = pb[i] ?? 0;
    if (va > vb) return 1;
    if (va < vb) return -1;
  }
  return 0;
}

export async function notifyOtaBundleReady(): Promise<void> {
  if (!Capacitor.isNativePlatform() || readyNotified) return;
  readyNotified = true;
  try {
    await LiveUpdate.ready();
  } catch {
    readyNotified = false;
  }
}

export async function getActiveOtaVersion(): Promise<string> {
  if (!Capacitor.isNativePlatform()) return APP_WEB_VERSION;
  try {
    const res = await LiveUpdate.getCurrentBundle();
    return res.bundleId || APP_WEB_VERSION;
  } catch {
    return APP_WEB_VERSION;
  }
}

async function fetchRemoteManifest(repoSlug: string): Promise<{ manifest?: OtaManifest; notFound?: boolean }> {
  const manifestUrl = buildOtaManifestUrl(repoSlug);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 8000);
  try {
    const res = await fetch(`${manifestUrl}?t=${Date.now()}`, {
      cache: 'no-store',
      signal: controller.signal,
    });
    if (res.status === 404) return { notFound: true };
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const data = (await res.json()) as Partial<OtaManifest>;
    if (!data?.version || !data?.url) throw new Error('INVALID_MANIFEST');
    return {
      manifest: {
        version: String(data.version).trim(),
        url: String(data.url).trim(),
        checksum: data.checksum ? String(data.checksum).trim() : undefined,
        notes: data.notes ? String(data.notes).trim() : undefined,
        releasedAt: data.releasedAt ? String(data.releasedAt).trim() : undefined,
      },
    };
  } finally {
    clearTimeout(timer);
  }
}

export async function checkAndDownloadOtaUpdate(options: {
  repoSlug?: string;
  manual?: boolean;
  onStateChange?: (state: OtaState) => void;
} = {}): Promise<OtaState> {
  if (inFlightCheck) return inFlightCheck;

  const { repoSlug = DEFAULT_OTA_REPO_SLUG, manual = false, onStateChange } = options;
  const emit = (state: OtaState): OtaState => {
    onStateChange?.(state);
    return state;
  };

  const run = async (): Promise<OtaState> => {
    const isNative = Capacitor.isNativePlatform();
    const currentVersion = await getActiveOtaVersion();
    if (!isNative && !manual) return { status: 'idle', currentVersion };

    if (manual) {
      emit({ status: 'checking', currentVersion, message: 'Đang kiểm tra gói OTA...' });
    }

    try {
      const { manifest, notFound } = await fetchRemoteManifest(repoSlug);
      if (notFound || !manifest) {
        if (!manual) return emit({ status: 'idle', currentVersion });
        return emit({
          status: 'up-to-date',
          currentVersion,
          message: `Đang chạy v${currentVersion}. Nhánh OTA trên GitHub chưa có bản cập nhật nào.`,
        });
      }

      if (compareSemver(manifest.version, currentVersion) <= 0) {
        if (!manual) return emit({ status: 'idle', currentVersion });
        return emit({
          status: 'up-to-date',
          currentVersion,
          remoteVersion: manifest.version,
          message: `Bạn đang dùng bản mới nhất (v${currentVersion}).`,
        });
      }

      if (!isNative) {
        return emit({
          status: 'web-preview',
          currentVersion,
          remoteVersion: manifest.version,
          message: `Đã có gói OTA v${manifest.version}. Trên điện thoại, app sẽ tự tải bản này không cần cài APK.`,
        });
      }

      await notifyOtaBundleReady();
      const blocked = await LiveUpdate.getBlockedBundles();
      if (blocked.bundleIds.includes(manifest.version)) {
        return emit({ status: 'up-to-date', currentVersion, message: `Bản ổn định v${currentVersion}.` });
      }

      const nextBundle = await LiveUpdate.getNextBundle();
      if (nextBundle.bundleId !== manifest.version) {
        const downloaded = await LiveUpdate.getDownloadedBundles();
        if (!downloaded.bundleIds.includes(manifest.version)) {
          emit({
            status: 'downloading',
            currentVersion,
            remoteVersion: manifest.version,
            progress: 0,
            message: `Đang tải cập nhật OTA v${manifest.version}...`,
          });

          let progressHandle: PluginListenerHandle | null = null;
          try {
            progressHandle = await LiveUpdate.addListener('downloadBundleProgress', (ev) => {
              if (ev.bundleId === manifest.version) {
                emit({
                  status: 'downloading',
                  currentVersion,
                  remoteVersion: manifest.version,
                  progress: Math.min(100, Math.max(0, Math.round(ev.progress * 100))),
                  message: `Đang tải OTA v${manifest.version}...`,
                });
              }
            });
            await LiveUpdate.downloadBundle({
              url: manifest.url,
              bundleId: manifest.version,
              artifactType: 'zip',
              ...(manifest.checksum ? { checksum: manifest.checksum } : {}),
            });
          } finally {
            await progressHandle?.remove().catch(() => undefined);
          }
        }
        await LiveUpdate.setNextBundle({ bundleId: manifest.version });
      }

      return emit({
        status: 'ready-to-apply',
        currentVersion,
        remoteVersion: manifest.version,
        releaseNotes: manifest.notes,
        progress: 100,
        message: `Đã tải xong v${manifest.version}! Khởi động lại để áp dụng (không cần tải APK).`,
      });
    } catch {
      if (!manual) return emit({ status: 'idle', currentVersion });
      return emit({
        status: 'error',
        currentVersion,
        message: 'Không kiểm tra được OTA lúc này.',
      });
    }
  };

  inFlightCheck = run().finally(() => {
    inFlightCheck = null;
  });
  return inFlightCheck;
}

export async function applyOtaUpdateNow(): Promise<void> {
  if (!Capacitor.isNativePlatform()) return;
  await LiveUpdate.reload();
}
