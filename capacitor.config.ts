import type { CapacitorConfig } from '@capacitor/cli';

const config: CapacitorConfig = {
  appId: 'com.locstudio.clipai',
  appName: 'ClipAI Studio',
  webDir: 'dist',
  android: {
    backgroundColor: '#F4EFE6',
    allowMixedContent: true,
  },
  plugins: {
    Haptics: {},
    LiveUpdate: {
      autoBlockRolledBackBundles: true,
      autoDeleteBundles: true,
      readyTimeout: 10000,
    },
    Preferences: {},
  },
};

export default config;
