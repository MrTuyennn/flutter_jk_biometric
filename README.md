# flutter_jk_biometric

[![pub package](https://img.shields.io/pub/v/flutter_jk_biometric.svg)](https://pub.dev/packages/flutter_jk_biometric)

Stores a secret string (e.g. a password) behind the device's fingerprint/Face ID sensor.

Unlike `flutter_secure_storage` — which only encrypts at rest and lets the app read the
value back anytime — every `readSecret` call here goes through a Keystore key (Android)
or a Keychain access control (iOS) that the OS refuses to use until the user
authenticates.

Saving differs by platform. On Android the encryption itself needs the authenticated key,
so the OS enforces it too. iOS allows a protected Keychain item to be written or deleted
without authentication, so there the plugin shows the prompt and checks its result
itself: code able to tamper with your app's process could skip that check and overwrite a
secret (this doesn't let it read the stored one). `deleteSecret` never prompts.

By default a secret is also tied to the biometric enrollment — see
[When enrollment changes](#when-enrollment-changes).

## Platform support

| Android | iOS |
|---------|-----|
| ✅ minSdk 24, Keystore + `BiometricPrompt` | ✅ iOS 15+, Keychain + `LocalAuthentication` |

## Installation

Add the dependency to your `pubspec.yaml`:

```yaml
dependencies:
  flutter_jk_biometric: ^1.0.2
```

Or, until it's published on pub.dev, point straight at the GitHub repo:

```yaml
dependencies:
  flutter_jk_biometric:
    git:
      url: https://github.com/MrTuyennn/flutter_jk_biometric.git
```

Then run:

```sh
flutter pub get
```

### Android setup

The biometric prompt (`BiometricPrompt`) needs a `FragmentActivity` host. If your
`MainActivity` extends `FlutterActivity`, change it to `FlutterFragmentActivity`:

```kotlin
package com.example.app

import io.flutter.embedding.android.FlutterFragmentActivity

class MainActivity : FlutterFragmentActivity()
```

The `android.permission.USE_BIOMETRIC` permission is already declared by this plugin and
merges into your app automatically — no manifest changes needed. Minimum `minSdk` is 24.

### iOS setup

Add a `NSFaceIDUsageDescription` entry to `ios/Runner/Info.plist` (required or Face ID
silently fails):

```xml
<key>NSFaceIDUsageDescription</key>
<string>Face ID is used to protect your saved secrets.</string>
```

## Usage

```dart
import 'package:flutter_jk_biometric/flutter_jk_biometric.dart';

const vault = FlutterJkBiometric();

// 1. Check whether the device can show a biometric prompt right now.
final availability = await vault.checkAvailability();
if (availability == BiometricAvailability.available) {
  // 2. Save a secret — prompts for biometric auth, then encrypts and stores it.
  await vault.saveSecret(
    key: 'login',
    secret: 'p@ss',
    reason: 'Authenticate to save your password',
    negativeButtonText: 'Cancel',
  );

  // 3. Read it back — prompts again, then decrypts.
  final secret = await vault.readSecret(
    key: 'login',
    reason: 'Authenticate to read your password',
    negativeButtonText: 'Cancel',
  );

  // 4. Check whether something is saved, without showing a prompt.
  final saved = await vault.hasSecret(key: 'login');

  // 5. Delete it — also without a prompt.
  await vault.deleteSecret(key: 'login');
}
```

`key` namespaces multiple secrets under one vault (e.g. `'login'` vs `'withdrawal_pin'`) —
each gets its own native Keystore/Keychain item. It's an identifier, not a secret itself:
it's stored unencrypted (in `SharedPreferences` entry names on Android — and, for secrets
saved by 1.0.1 or earlier, in the Keystore alias — and as the Keychain account attribute
on iOS) — don't put sensitive data in it.

`negativeButtonText` only applies on **Android**, and only when `allowDeviceCredential`
is `false` (it labels the cancel button on `BiometricPrompt`; Android forbids a custom
negative button once the device PIN/pattern/password fallback is enabled, since the
system supplies its own "use PIN" affordance instead). iOS's Face ID/Touch ID dialog has
its own system-provided cancel button and ignores this value — pass a localized string
regardless, since Android still needs it.

### Checking availability

`BiometricAvailability` has four values:

- `available` — hardware present and at least one biometric enrolled.
- `noHardware` — no biometric sensor on this device (or it's permanently disabled).
- `notEnrolled` — hardware present but nothing enrolled yet; send the user to OS settings.
- `unknown` — the platform returned something this plugin doesn't recognize.

Call `getAvailableBiometrics()` for adaptive UI (e.g. showing a Face ID vs. fingerprint
icon). It returns an empty list when no biometric can be used. iOS reports the enrolled
type; Android doesn't reveal it, so once any strong biometric is enrolled the list holds
every sensor the device has.

```dart
final types = await vault.getAvailableBiometrics(); // e.g. [BiometricType.face]
```

### Falling back to the device PIN/pattern/password

Pass `allowDeviceCredential: true` to `saveSecret`/`readSecret` to let the user
authenticate with their device credential when biometrics aren't usable (not enrolled,
sensor dirty, etc.) instead of only ever offering biometrics:

```dart
await vault.saveSecret(
  key: 'login',
  secret: 'p@ss',
  reason: 'Authenticate to save your password',
  negativeButtonText: 'Cancel',
  allowDeviceCredential: true,
);
```

On **iOS** this makes the "Enter Password" button of the Face ID/Touch ID dialog open the
device passcode screen. Without it that button is hidden, because the passcode can't open
a biometric-only secret. Save with `allowDeviceCredential: true` as well as reading with
it; the value used at save time decides what can open the secret.

On **Android** this is only honored on **Android 11+ (API 30+)**; on older Android it's
ignored and the call stays biometric-only, since combining the device credential fallback
with the hardware-backed crypto key isn't supported by the platform below that version.

### When enrollment changes

What a secret survives is fixed by the `allowDeviceCredential` value it was saved with.

- `false` (default): the secret is invalidated when biometrics change — on Android when a
  new one is enrolled or all are removed (removing one of several doesn't count), on iOS
  when one is added or removed. Expect
  `keyInvalidated` from `readSecret`, then save again.
- `true`: the secret **survives** these changes, including a newly added fingerprint or
  face, so anyone who knows the device PIN/passcode can enroll their own and read it. On
  Android below 11 the flag is ignored and the `false` behaviour applies.

On Android, removing the screen lock invalidates both kinds. To change a secret's
setting, save it again.

### Cancelling a prompt

```dart
final cancelled = await vault.stopAuthentication(); // true if a prompt was showing
```

The pending `saveSecret`/`readSecret` call fails with `userCancelled`. The same happens
if `deleteSecret` is called for the `key` it is working on.

### Error handling

`saveSecret`/`readSecret` throw `FlutterJkBiometricException`:

```dart
try {
  await vault.readSecret(
    key: 'login',
    reason: 'Authenticate to read your password',
    negativeButtonText: 'Cancel',
  );
} on FlutterJkBiometricException catch (e) {
  if (e.isUserCancelled) {
    // User dismissed/declined the prompt.
  } else if (e.isKeyInvalidated) {
    // Biometric enrollment changed since the save — drop your "biometrics
    // enabled" flag and ask the user to re-enable.
  } else if (e.isLockedOut) {
    // Too many failed attempts — sensor temporarily locked, try again shortly.
  } else if (e.isLockedOutPermanently) {
    // Won't clear on its own — the user must unlock with their device
    // PIN/pattern/password first.
  } else if (e.isNoData) {
    // readSecret was called for a key with nothing saved.
  } else if (e.isAuthInProgress) {
    // Another saveSecret/readSecret call already has a prompt showing.
  } else if (e.isAuthFailed) {
    // iOS only: the attempts didn't match and the system gave up.
  } else if (e.isInvalidArgs) {
    // An empty `reason`, or an empty `negativeButtonText` where Android needs one.
  }
}
```

## Example

See [`example/`](example) for a complete runnable app exercising every method.

## License

[MIT](LICENSE)
