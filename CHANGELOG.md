## 1.0.2

Security

* Fix (Android): re-saving a secret with `allowDeviceCredential: false` now really makes
  it biometric-only. Earlier releases reused the first Keystore key, so a key created
  with the PIN fallback (even by a cancelled save) kept accepting the PIN. **Secrets
  saved by 1.0.1 or earlier keep their old key until your app saves them again.**
* Fix: `deleteSecret` now cancels a pending `saveSecret`/`readSecret` for the same key,
  from any Flutter engine, so a deleted secret is no longer written back.

Crashes and stuck calls

* Fix (Android): `stopAuthentication()` no longer crashes the app with
  "Reply already submitted".
* Fix (iOS): an empty `reason` no longer crashes the app.
* Fix: empty `reason` (and, on Android, an empty `negativeButtonText` where one is
  needed) fails with `INVALID_ARGS` instead of leaving later calls stuck on
  `AUTH_IN_PROGRESS`.
* Fix (Android): a call made while the app is in the background fails with
  `SYSTEM_ERROR` instead of staying pending.
* Fix: a call made right after cancelling a prompt now works. On Android its prompt waits
  for the cancelled one to close.

Other

* Fix (iOS): a save that fails to write no longer destroys the previously saved secret.
* Fix (iOS): with `allowDeviceCredential: false`, hide the "Enter Password" button, which
  only made the call fail with `SYSTEM_ERROR`.
* Fix (iOS): add the `UserDefaults` reason to the privacy manifest and ship the manifest
  with both Swift Package Manager and CocoaPods.
* Change (Android): `getAvailableBiometrics()` returns an empty list when no strong
  biometric is enrolled.
* Change (iOS): attempts that don't match now fail with `AUTH_FAILED`
  (`isAuthFailed`) instead of `SYSTEM_ERROR`.
* Change (Android): saving over a key invalidated by an enrollment change now succeeds
  instead of failing once with `KEY_INVALIDATED`.
* Add `FlutterJkBiometricException.isInvalidArgs` and `isAuthFailed`.
* Correct the README's description of what the OS enforces and of which secrets survive
  enrollment changes.
* Downgrading to 1.0.1 or earlier is not supported: secrets saved by this release are
  reported as invalidated and removed.

## 1.0.1

* Fix: `saveSecret`/`readSecret` now reject a concurrent call with
  `FlutterJkBiometricException.isAuthInProgress` instead of risking a crash
  (Android) or stacking a second Face ID/Touch ID prompt (iOS) when two calls
  overlap.
* Fix (Android): if the host `Activity` is detached while a biometric prompt
  is showing, the pending `saveSecret`/`readSecret` call is now failed with
  `ACTIVITY_DETACHED` instead of leaving the Dart `Future` pending forever.
* Fix (iOS): `readSecret` now authenticates via an explicit `LAContext` and
  passes it to the Keychain query via `kSecUseAuthenticationContext`, instead
  of the deprecated (and on current iOS, largely ignored by Face ID)
  `kSecUseOperationPrompt`. The `reason` text is now reliably shown.
* Add `allowDeviceCredential` parameter to `saveSecret`/`readSecret` to allow
  falling back to the device PIN/pattern/password when biometrics aren't
  usable. Honored on Android 11+ (API 30+); ignored on older Android, where
  the call stays biometric-only.
* Add `getAvailableBiometrics()`, reporting which `BiometricType`s
  (`fingerprint`/`face`/`iris`) are enrolled.
* Add `stopAuthentication()` to cancel an in-progress prompt programmatically.
* Add `FlutterJkBiometricException.isLockedOutPermanently`, distinct from
  `isLockedOut`: the former means the sensor won't unlock on its own and the
  user must enter their device PIN/pattern/password first.

## 1.0.0

* Initial release: biometric-gated secret storage (`saveSecret`/`readSecret`/`hasSecret`/
  `deleteSecret`) backed by Android Keystore (`BiometricPrompt`) and iOS Keychain
  (`LocalAuthentication`).
* `checkAvailability()` reports whether the device can show a biometric prompt right now
  (`available`/`noHardware`/`notEnrolled`/`unknown`).
* Failures surface as `FlutterJkBiometricException` with `isUserCancelled`,
  `isKeyInvalidated`, `isLockedOut`, and `isNoData` flags.
