# Endfield Local Server for Android

The Android app hosts the existing Zig configuration and game services on the phone. It validates an assets ZIP, runs both processes in a foreground service, and stores saves in its private runtime directory. The APK targets ARM64 devices running Android 9 or later.

| Service | Address on the phone |
| --- | --- |
| Configuration HTTP | `http://127.0.0.1:10001` |
| Game TCP | `127.0.0.1:30000` |

Use a compatible client with a configurable local server endpoint, or the server repository's synthetic headless client. Stock Endfield compatibility requires a supported custom endpoint and a compatible session handshake.

## On the phone

1. Install the APK and copy the matching assets ZIP into Downloads.
2. Open **Endfield Local Server**, select the ZIP with **Import assets**, and wait for validation to finish.
3. Tap **Start server**. When both listeners are ready, the app displays their addresses. **Stop server** is available from the app and the foreground notification.
4. To update the runtime, stop the server and import the new assets ZIP. Existing local saves stay in the app's private storage. Clearing app data or uninstalling also removes the local runtime and saves.

The initial import needs about 1.2 GiB of internal storage plus the ZIP. Importing a replacement temporarily needs room for both extracted copies. The runtime ZIP contains the server's configuration and database directories and is distributed separately from the APK.

## HTTPS for configuration

With the server running, open **Configuration HTTPS** and tap **Enable local HTTPS**. Select a PKCS#12 (`.p12` or `.pfx`) identity containing one private key and its current certificate with IP SAN `127.0.0.1`. Enter the identity password. The host enables `https://127.0.0.1:10443` for the current run and forwards its requests to the existing local configuration service. Stopping the host closes the HTTPS listener.

Use the certificate in a client configured to trust this local endpoint. The phone test completed TLS 1.3 and returned the local game endpoint from `GET /get_server_list`. The client also rejected an untrusted certificate and an incorrect hostname. `EndfieldHttps` logs the negotiated TLS version and loopback peer port.

## Local build

Install JDK 17 or later, Android SDK Platform 36, and the Android NDK. Set the SDK location in Android Studio or use `ANDROID_HOME`. Use the Zig version pinned in the server checkout.

From your server checkout, build the three ARM64 executables. Replace the output path if needed.

```powershell
zig build install build-asset-preflight -Dtarget=aarch64-linux-android -Dcpu=baseline `
  -Doptimize=ReleaseSafe -Dstrip=true --prefix /path/to/android-native
```

From this project, package them using the Gradle wrapper. Use Python 3.12 or newer to ZIP a matching runtime provisioned from the server checkout's `release/current.json` profile. Follow the server's asset provisioning instructions to prepare that runtime.

```powershell
.\tools\Build-AndroidApk.ps1 -NativeBinDirectory /path/to/android-native/bin -NdkRoot /path/to/ndk
py -3 tools/new_runtime_zip.py /path/to/server-runtime dist/endfield-runtime.zip
```

The APK lands at `dist/endfield-android-server-arm64-debug.apk`. To reuse fully cached Gradle dependencies, pass `-Offline`. `local.properties`, build intermediates, staged binaries, and generated artifacts are ignored.

The first local debug build uses server revision `79fc813aa32eb405e1fc6ecea56fbd3e4adf64dc` and runtime `1.7.2-vfs-29026241` (`697dc09d`).

## Same-device connection test

The separate `probe` APK uses the phone's loopback interface to exercise server discovery and a synthetic game session from an Android client process. Start **Endfield Local Server**. Open **Endfield Local Probe** and tap **Run local test**. A passing result shows the scene ID received from the server. The probe uses a dedicated synthetic local account.

```powershell
.\gradlew.bat :probe:assembleDebug
```

The probe APK is built at `probe/build/outputs/apk/debug/probe-debug.apk`. Keep the probe separate from the server APK and runtime ZIP. On the tested Android API 37 phone, the probe reported a connection refusal with the server stopped and passed twice with the server running, receiving scene 98 each time. Retail Endfield login requires a supported client endpoint and its compatible startup and authentication configuration.

The installed retail Android 1.7.2 package has version code 71. Its Android updater selects a built-in HTTPS service URL and uses OkHttp with its default trust settings. The local HTTPS listener serves clients configured to select and trust the local endpoint.

AnimeStudio read nine packaged VFS block indexes from the retail Play asset split, all at `28793826`. That establishes the bundled Android resource identity. Resources acquired after installation were outside that check. The current server release manifest pins Windows VFS `29026241`, so an Android startup profile requires its own verified resource metadata.

## Retail startup routing diagnostic

The separate `routeprobe` debug APK uses Android's VPN consent and selects the installed retail package. It observes Endfield's first outbound web-port TCP SYN, then opens a corresponding empty TCP connection to the config server on `127.0.0.1:10001`. The diagnostic drops application payloads. The phone test observed Endfield attempt port `443`. The probe's local source port `42792` matched the configuration server's idle timeout on peer port `42792`.

Use the current host debug build for the `EndfieldLoopback` log tag. Start the server, open **Endfield Route Probe**, start the probe, approve Android's VPN prompt, and launch Endfield without proceeding to login. Match the `local_source_port` in `EndfieldRouteProbe` to the `peer_port` in `EndfieldLoopback`. Close Endfield before tapping **Stop route probe** to restore its normal network route. The test establishes the route from a retail startup attempt to the local TCP listener. TLS, application requests, and login remain separate checks.

```powershell
.\gradlew.bat :routeprobe:assembleDebug
adb logcat -s EndfieldRouteProbe:I EndfieldLoopback:I
```

## Architecture references

- The Android wrapper model runs packaged executables from Android's native library directory and owns their lifecycle in a foreground service. [Syncthing Android wrapper](https://github.com/spencer-tsai/syncthing-android#architecture)
- Zig builds the ARM64 services separately from APK assembly. [ZigOnAndroid](https://github.com/davthecodercom/ZigOnAndroid) · [Vercel's native Android example](https://github.com/vercel-labs/native/tree/main/examples/android)
- Dusty is a Zig HTTP library. SamSyntax's project demonstrates an HTTP/1.1 server. The app delegates HTTP and game TCP to the existing Endfield services. [Dusty](https://github.com/lalinsky/dusty) · [SamSyntax Zig HTTP Server](https://github.com/SamSyntax/zig-http-server)
