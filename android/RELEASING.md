# Publishing Android previews

The [release workflow](../.github/workflows/android-release.yml) publishes a prerelease on pushes to `feat/android-port` on `LuMarans30/nv-rs`. It tags the pushed commit before starting the build so a later workflow edit can't block tag creation at publish time. A failed or canceled run can leave a tag without a release. The APK and licence notices are also available as Actions artifacts for 14 days.

Create a dedicated signing key **once**, in a private directory outside the checkout:

```sh
keytool -genkeypair -storetype PKCS12 -keystore nv-rs-android.p12 \
  -alias nv-rs-android -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=nv-rs Android'
base64 < nv-rs-android.p12 | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64 --repo LuMarans30/nv-rs
gh secret set ANDROID_KEYSTORE_PASSWORD --repo LuMarans30/nv-rs
```

Enter the keystore password at the secret prompt. Back up the keystore and password securely and never commit them. Reuse the same signing key so users can install updates in place. Once both secrets are set, push to `feat/android-port` or rerun a failed release workflow.
