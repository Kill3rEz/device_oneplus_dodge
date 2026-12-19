# BCR (Basic Call Recorder)

Unmodified release build of BCR by Andrew Gunnerson, licensed under the GNU
General Public License v3.0 (see LICENSE). The source code for this exact
version is available at https://github.com/chenxiaolong/BCR/tree/v3.12.

- Version: 3.12, from BCR-3.12-release.zip
  (https://github.com/chenxiaolong/BCR/releases/tag/v3.12)
- The zip's SSH signature verifies against chenxiaolong_trusted_keys
  (https://github.com/chenxiaolong/chenxiaolong/blob/master/VERIFY_SSH_SIGNATURES.md).
- BCR.apk is system/priv-app/com.chiller3.bcr/app-release.apk from that zip.
  sha256 d3075dbb3d7f5fa067a59c5a17fa455facb11dc84ef0debd652fa252637091de
- APK signing certificate SHA-256, as published in the upstream README:
  d16f9b375df668c58ef4bb855eae959713d6d02e45f7f2c05ce2c27ae944f4f9
- privapp-permissions-com.chiller3.bcr.xml is system/etc/permissions/ from that zip.

The APK keeps its upstream signature, so users can install newer releases from
GitHub over it. To update here, verify a new release the same way, replace
BCR.apk and the permissions file, and update this README.

Call recording stays off until the user turns it on in BCR. BCR does not
announce the recording to the other party; whether recording a call is legal
depends on where the user is.
