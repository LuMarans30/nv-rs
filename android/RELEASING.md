# Publishing Android previews

The [release workflow](../.github/workflows/android-release.yml) runs when you push an `android-preview-*` tag to `LuMarans30/nv-rs`. It builds the tagged commit and publishes the signed APK and licence notices to a prerelease for that same tag. Branch pushes do not publish. The APK and notices are also available as Actions artifacts for 14 days.

Create a dedicated signing key **once**, in a private directory outside the checkout:

```sh
keytool -genkeypair -storetype PKCS12 -keystore nv-rs-android.p12 \
  -alias nv-rs-android -keyalg RSA -keysize 2048 -validity 10000 -dname 'CN=nv-rs Android'
base64 < nv-rs-android.p12 | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64 --repo LuMarans30/nv-rs
gh secret set ANDROID_KEYSTORE_PASSWORD --repo LuMarans30/nv-rs
```

Enter the keystore password at the secret prompt. Back up the keystore and password securely and never commit them. Reuse the same signing key so users can install updates in place.

## Tag and publish

Once both secrets are set, choose the reviewed commit containing the release workflow and push one new tag. For example, with that commit checked out:

```sh
commit=$(git rev-parse HEAD)
tag=android-preview-2026-12-07.1  # Use a new name for each preview.
git show --no-patch --oneline "$commit"
git tag "$tag" "$commit"
git push https://github.com/LuMarans30/nv-rs.git "refs/tags/$tag"
```

Check that Actions runs **Android APK release** for that tag and that the prerelease has both assets. If the run fails or is canceled, rerun it in Actions without moving or re-pushing the tag. A retry can finish an existing draft and leaves an already published release unchanged. Use a new tag if the commit needs changes.
