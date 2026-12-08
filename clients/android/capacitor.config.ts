import type { CapacitorConfig } from '@capacitor/cli';

const NIGHTCORD_ORIGIN = 'https://nightcord.esahhk.xyz';

const config: CapacitorConfig = {
  appId: 'xyz.esahhk.nightcord',
  appName: 'Nightcord',
  webDir: 'www',
  backgroundColor: '#3E365B',
  server: {
    url: `${NIGHTCORD_ORIGIN}/`,
    cleartext: false,
    allowNavigation: ['nightcord.esahhk.xyz'],
  },
  android: {
    allowMixedContent: false,
    captureInput: false,
    webContentsDebuggingEnabled: false,
    backgroundColor: '#3E365B',
  },
  plugins: {
    SplashScreen: {
      launchAutoHide: true,
      launchShowDuration: 600,
      backgroundColor: '#3E365B',
      showSpinner: false,
      splashFullScreen: false,
      splashImmersive: false,
    },
    StatusBar: {
      overlaysWebView: false,
      style: 'DARK',
      backgroundColor: '#3E365B',
    },
    SystemBars: {
      insetsHandling: 'disable',
      style: 'DARK',
    },
  },
};

export default config;
