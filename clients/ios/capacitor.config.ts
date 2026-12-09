import type { CapacitorConfig } from '@capacitor/cli';

const config: CapacitorConfig = {
  appId: 'xyz.esahhk.nightcord',
  appName: 'Nightcord',
  webDir: 'www',
  backgroundColor: '#3E365B',
  server: {
    iosScheme: 'capacitor',
    hostname: 'localhost',
    allowNavigation: ['127.0.0.1', 'nightcord.esahhk.xyz'],
  },
  ios: {
    contentInset: 'automatic',
    allowsLinkPreview: false,
    scrollEnabled: true,
    backgroundColor: '#3E365B',
  },
  plugins: {
    SplashScreen: {
      launchAutoHide: true,
      launchShowDuration: 0,
      backgroundColor: '#3E365B',
      showSpinner: false,
    },
    StatusBar: {
      style: 'DARK',
      backgroundColor: '#3E365B',
    },
  },
};

export default config;
