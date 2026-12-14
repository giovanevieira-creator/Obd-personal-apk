const fs = require('fs');
const path = require('path');

const javaDestDir = path.join('android', 'app', 'src', 'main', 'java', 'com', 'obdpersonal', 'utility');
fs.mkdirSync(javaDestDir, { recursive: true });

fs.copyFileSync('MainActivity.java', path.join(javaDestDir, 'MainActivity.java'));
fs.copyFileSync('ObdNativePlugin.java', path.join(javaDestDir, 'ObdNativePlugin.java'));

const manifestPath = path.join('android', 'app', 'src', 'main', 'AndroidManifest.xml');
let manifest = fs.readFileSync(manifestPath, 'utf8');

const permissionsXml = `
    <uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
    <uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />
    <uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
    <uses-permission android:name="android.permission.BLUETOOTH_SCAN" android:usesPermissionFlags="neverForLocation" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
`;

if (!manifest.includes('android.permission.BLUETOOTH_CONNECT')) {
  manifest = manifest.replace('<application', permissionsXml + '\n    <application');
}

if (!manifest.includes('usesCleartextTraffic')) {
  manifest = manifest.replace('<application', '<application android:usesCleartextTraffic="true"');
}

fs.writeFileSync(manifestPath, manifest, 'utf8');
console.log('Android native plugin and Bluetooth Classic permissions configured successfully.');
