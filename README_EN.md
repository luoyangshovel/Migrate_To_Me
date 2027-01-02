# Migrate To Me

[简体中文](README.md) | English

Migrate To Me is an LSPosed module based on libxposed API 102. It removes system restrictions imposed by phone vendors' phone-transfer apps on devices from other brands. Once installed, a rooted third-party device can use these official transfer apps to migrate data across brands.

> [!WARNING]
The only human-written file in this project is README.md; all other files are AI-generated (AIGC).

> This project is still **experimental**. It has only been tested on a small number of devices and app versions. Please make sure to back up important data before use.

---

## Supported Transfer Apps

| App | Target Version |
| --- | --- |
| 手机搬家 (Phone Transfer, `com.coloros.backuprestore`) | 17.6.2 (170602) |
| 小米换机 (Mi Mover, `com.miui.huanji`) | 4.7.0.0 (47000) |
| 互传 (EasyShare, `com.vivo.easyshare`) | 7.7.0.1 (9700001) |
| 荣耀换机克隆 (Honor Clone, `com.hihonor.android.clone`) | 162.0.1.300 (1620001300) |
| 换机助手 (Meizu Data Migration, `com.meizu.datamigration`) | 12.1.1 (12001001) |
| 华为手机克隆 (Huawei Phone Clone, `com.hicloud.android.clone`) | 14.5.0.810 (1410500810) |

Installation packages of the compatible app versions can be downloaded from the separate repository [Migrate_To_Me_Apps](https://github.com/luoyangshovel/Migrate_To_Me_Apps).

The apps listed above are all Mainland China versions. Due to vendor system differences, there may be issues such as inability to pair with versions outside Mainland China, or other problems.

## Requirements

- Android 8.1 or later (`minSdk 27`).
- A rooted device (KernelSU / Magisk, etc.), with root permission granted to the target transfer app in your root manager.
- LSPosed with support for libxposed API 102 installed.
- The corresponding transfer app from the table above installed (a version close to the targeted one is recommended; large version differences may break compatibility).

---

## Installation & Usage

1. Download the released APK or build it yourself, then install it.
2. Enable **Migrate To Me** in the LSPosed manager and check the transfer apps you want it to apply to.
3. Restart the checked target apps to make the module take effect.
4. Grant root permission to the transfer app, then open it.
5. Follow the transfer app's original workflow to migrate your data.

---

## Building

Requirements:

- JDK 17
- Android SDK (`compileSdk 37`, `build-tools 36.0.0`)
- Set `sdk.dir` in `local.properties`
- Set signing information in `keystore.properties`

Build from the command line:

```bash
# Linux / macOS
./gradlew assembleRelease

# Windows
gradlew.bat assembleRelease
```

The build output is located at `app/build/outputs/apk/release/app-release.apk` and can be installed directly.

---

## How It Works

- The module uses LSPosed with `staticScope=true` to inject only into the main processes of the apps declared in `scope.list`.
- It hooks app lifecycle and key business methods inside the target process, supplying or spoofing vendor system services on non-vendor devices, bypassing restrictions, and delegating missing privileged operations to root.

---

## Notes & Known Limitations

- This is an experimental project and has not been fully verified on a wide range of devices and system versions. Data restoration cannot be guaranteed to complete on every device.
- Compatibility logic depends on the internal implementation of each transfer app. Updates to the target apps may break it, requiring re-adaptation.
- If a restored app crashes, loses data, or shows permission errors, it is usually caused by version incompatibility of the target app itself or the original data state; you may try updating/reinstalling the target app and migrating again.
- Limitations of the transfer apps themselves (for example, migration policies for chat history data) are original behavior of those apps; this module does not modify the actual data content.
- When Huawei Phone Clone restores onto the target device, Data of apps outside Huawei's trust-list is migrated only when the peer (old phone) also has this module installed; otherwise, only the APKs are transferred.

---

## Risk Notice & Disclaimer

This project is still experimental and has only undergone limited testing by the author. The author cannot guarantee that data restoration will complete successfully in all cases. The author assumes no responsibility for any data anomalies or losses caused by using this project; all related risks and consequences are borne solely by the user.

Using this project may cause, but is not limited to, the following issues:

1. Contacts, call logs, SMS messages, and media files may be missing, duplicated, corrupted, or misordered, potentially causing related database crashes;
2. App crashes or data loss.

Be sure to check the integrity of your data after restoration, and back up important data in advance. If you do not accept the above risks, please do not use this project.
