import type { CapacitorConfig } from '@capacitor/cli';

const config: CapacitorConfig = {
  appId: 'com.deepseek.web',
  appName: 'DeepSeek ce',
  webDir: 'dist',
  // 本地模型服务走 http 回环地址，允许 WebView 从 https://localhost 请求明文内容
  server: {
    cleartext: true
  },
  android: {
    allowMixedContent: true
  }
};

export default config;
