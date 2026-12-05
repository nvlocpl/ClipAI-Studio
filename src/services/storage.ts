import { Preferences } from '@capacitor/preferences';
import { DEFAULT_STUDIO_SETTINGS, type StudioSettings } from '../types/clipai';

const SETTINGS_KEY = 'clipai_studio_settings_v1';

export async function loadSettings(): Promise<StudioSettings> {
  try {
    const { value } = await Preferences.get({ key: SETTINGS_KEY });
    if (!value) return DEFAULT_STUDIO_SETTINGS;
    return { ...DEFAULT_STUDIO_SETTINGS, ...(JSON.parse(value) as Partial<StudioSettings>) };
  } catch {
    return DEFAULT_STUDIO_SETTINGS;
  }
}

export async function saveSettings(settings: StudioSettings): Promise<void> {
  await Preferences.set({ key: SETTINGS_KEY, value: JSON.stringify(settings) });
}
