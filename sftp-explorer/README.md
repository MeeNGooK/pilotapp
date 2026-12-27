# SFTP Explorer

Independent experimental Android 8+ app. Direct SFTP with password authentication, known-host verification, directory navigation, upload/download through Android's document picker and detailed error messages. No credentials in GitHub or persistent password storage. Compare the host fingerprint against a trusted source before accepting a new key.

Build: Actions > SFTP Explorer APK > latest successful run > Artifacts > sftp-explorer-apk. Unzip and install app-debug.apk. Debug signed, test only. Builds may use different signing keys.

No ProxyJump, private-key authentication, preview, background transfer, resume or deletion yet. Upload checks for an existing destination but is not atomic against concurrent writers; failed transfers may leave partial files. Runtime testing is required.
