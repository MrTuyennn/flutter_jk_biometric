import Flutter
import LocalAuthentication
import Security
import UIKit

private let channelName = "flutter_jk_biometric"
private let keychainService = "com.jk.flutter_jk_biometric"
private let existsFlagPrefix = "com.jk.flutter_jk_biometric.exists."
// Unprotected items naming the slot in use. Kept in the Keychain, not
// UserDefaults, because the write must be durable before the old item goes.
private let pointerService = "\(keychainService).current"
// Releases up to 1.0.1 stored every item under `keychainService`. Saves now
// alternate between these two, so the previous item survives until its
// replacement is stored.
private let slotServices = ["\(keychainService).a", "\(keychainService).b"]

public class FlutterJkBiometricPlugin: NSObject, FlutterPlugin {
  private struct PendingAuth {
    let context: LAContext
    // The key being saved or read, so deleteSecret can cancel the call.
    let key: String
    let result: FlutterResult
  }

  // One instance per Flutter engine; a delete from any of them must reach a
  // prompt pending in another. Main thread only.
  private static let instances = NSHashTable<FlutterJkBiometricPlugin>.weakObjects()

  // Only one Face ID/Touch ID prompt should be on screen at a time. Whoever
  // clears this answers the Dart call. Main thread only.
  private var pending: PendingAuth?

  public override init() {
    super.init()
    Self.instances.add(self)
  }

  public static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(name: channelName, binaryMessenger: registrar.messenger())
    let instance = FlutterJkBiometricPlugin()
    registrar.addMethodCallDelegate(instance, channel: channel)
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    let args = call.arguments as? [String: Any]

    switch call.method {
    case "checkAvailability":
      result(checkAvailability())

    case "getAvailableBiometrics":
      result(getAvailableBiometrics())

    case "saveSecret":
      guard let key = args?["key"] as? String,
        let secret = args?["secret"] as? String,
        // LAContext raises an uncatchable exception for an empty reason.
        let reason = args?["reason"] as? String, !reason.isEmpty
      else {
        result(invalidArgsError())
        return
      }
      let allowDeviceCredential = args?["allowDeviceCredential"] as? Bool ?? false
      saveSecret(
        key: key, secret: secret, reason: reason, allowDeviceCredential: allowDeviceCredential,
        result: result)

    case "readSecret":
      guard let key = args?["key"] as? String,
        let reason = args?["reason"] as? String, !reason.isEmpty
      else {
        result(invalidArgsError())
        return
      }
      let allowDeviceCredential = args?["allowDeviceCredential"] as? Bool ?? false
      readSecret(
        key: key, reason: reason, allowDeviceCredential: allowDeviceCredential, result: result)

    case "hasSecret":
      guard let key = args?["key"] as? String else {
        result(invalidArgsError())
        return
      }
      result(existsFlag(key))

    case "deleteSecret":
      guard let key = args?["key"] as? String else {
        result(invalidArgsError())
        return
      }
      // A pending save would write the secret back, and a pending read would
      // find it gone and blame an enrollment change.
      for instance in Self.instances.allObjects where instance.pending?.key == key {
        instance.cancelPending(message: "The key was deleted while a prompt was pending")
      }
      deleteSecret(key: key)
      result(nil)

    case "stopAuthentication":
      result(cancelPending(message: "Authentication was cancelled programmatically"))

    default:
      result(FlutterMethodNotImplemented)
    }
  }

  private func invalidArgsError() -> FlutterError {
    FlutterError(
      code: "INVALID_ARGS", message: "Missing or empty required arguments", details: nil)
  }

  private func authInProgressError() -> FlutterError {
    FlutterError(
      code: "AUTH_IN_PROGRESS", message: "A biometric prompt is already in progress", details: nil)
  }

  private func checkAvailability() -> String {
    let context = LAContext()
    var error: NSError?
    if context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &error) {
      return "available"
    }
    switch (error as? LAError)?.code {
    case .biometryNotAvailable:
      return "noHardware"
    case .biometryNotEnrolled:
      return "notEnrolled"
    default:
      return "unknown"
    }
  }

  private func getAvailableBiometrics() -> [String] {
    let context = LAContext()
    var error: NSError?
    guard context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &error) else {
      return []
    }
    switch context.biometryType {
    case .faceID:
      return ["face"]
    case .touchID:
      return ["fingerprint"]
    default:
      return []
    }
  }

  private func policy(allowDeviceCredential: Bool) -> LAPolicy {
    allowDeviceCredential ? .deviceOwnerAuthentication : .deviceOwnerAuthenticationWithBiometrics
  }

  private func promptContext(allowDeviceCredential: Bool) -> LAContext {
    let context = LAContext()
    // The passcode can't open a biometric-only secret, so hide the "Enter
    // Password" button: tapping it would only fail the call.
    if !allowDeviceCredential {
      context.localizedFallbackTitle = ""
    }
    return context
  }

  private func existsFlagKey(_ key: String) -> String { existsFlagPrefix + key }

  private func existsFlag(_ key: String) -> Bool {
    UserDefaults.standard.bool(forKey: existsFlagKey(key))
  }

  private func setExistsFlag(_ key: String, _ value: Bool) {
    UserDefaults.standard.set(value, forKey: existsFlagKey(key))
    // Otherwise the flag can be lost if the app is killed right after a save.
    UserDefaults.standard.synchronize()
  }

  /// The Keychain service holding what is currently saved under `key`, or `nil`
  /// if the Keychain couldn't be asked.
  private func currentService(_ key: String) -> String? {
    var query = baseQuery(key, service: pointerService)
    query[kSecReturnData as String] = true
    var item: CFTypeRef?
    switch SecItemCopyMatching(query as CFDictionary, &item) {
    case errSecSuccess:
      return (item as? Data).flatMap { String(data: $0, encoding: .utf8) }
    case errSecItemNotFound:
      return keychainService
    default:
      return nil
    }
  }

  private func setCurrentService(_ service: String, for key: String) -> OSStatus {
    let query = baseQuery(key, service: pointerService)
    let value: [String: Any] = [kSecValueData as String: Data(service.utf8)]
    let status = SecItemUpdate(query as CFDictionary, value as CFDictionary)
    guard status == errSecItemNotFound else { return status }
    var newItem = query.merging(value) { $1 }
    newItem[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
    return SecItemAdd(newItem as CFDictionary, nil)
  }

  private func baseQuery(_ key: String, service: String) -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: key,
    ]
  }

  /// Keychain writes to a biometry/passcode-protected item never trigger the
  /// prompt themselves, so we authenticate explicitly first — matching the
  /// read path, which always requires a fresh prompt.
  private func saveSecret(
    key: String, secret: String, reason: String, allowDeviceCredential: Bool,
    result: @escaping FlutterResult
  ) {
    guard pending == nil else {
      result(authInProgressError())
      return
    }

    let context = promptContext(allowDeviceCredential: allowDeviceCredential)
    pending = PendingAuth(context: context, key: key, result: result)
    context.evaluatePolicy(policy(allowDeviceCredential: allowDeviceCredential), localizedReason: reason) {
      success, error in
      DispatchQueue.main.async {
        guard self.claimPending(context) else { return }
        guard success else {
          result(self.flutterError(forLAError: error))
          return
        }
        self.writeToKeychain(
          key: key, secret: secret, allowDeviceCredential: allowDeviceCredential, result: result)
      }
    }
  }

  private func writeToKeychain(
    key: String, secret: String, allowDeviceCredential: Bool, result: @escaping FlutterResult
  ) {
    // `.userPresence` accepts the device passcode as a fallback;
    // `.biometryCurrentSet` requires biometrics and is dropped by the OS if
    // enrollment changes (surfaced as KEY_INVALIDATED on the next read).
    let flags: SecAccessControlCreateFlags = allowDeviceCredential ? .userPresence : .biometryCurrentSet
    guard
      let accessControl = SecAccessControlCreateWithFlags(
        nil,
        kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
        flags,
        nil
      )
    else {
      result(
        FlutterError(
          code: "SYSTEM_ERROR", message: "Could not create SecAccessControl", details: nil))
      return
    }

    // Access-control attributes can't be updated in place, so add a new item
    // in the free slot and remove the old one only once that has succeeded.
    guard let current = currentService(key) else {
      result(keychainUnavailableError())
      return
    }
    let target = current == slotServices[0] ? slotServices[1] : slotServices[0]
    // Clears a leftover from an interrupted save or an earlier install.
    SecItemDelete(baseQuery(key, service: target) as CFDictionary)

    var addQuery = baseQuery(key, service: target)
    addQuery[kSecValueData as String] = secret.data(using: .utf8)
    addQuery[kSecAttrAccessControl as String] = accessControl

    var status = SecItemAdd(addQuery as CFDictionary, nil)
    if status == errSecSuccess {
      status = setCurrentService(target, for: key)
      if status != errSecSuccess {
        SecItemDelete(baseQuery(key, service: target) as CFDictionary)
      }
    }
    guard status == errSecSuccess else {
      result(
        FlutterError(
          code: "SYSTEM_ERROR", message: "Keychain write failed (\(status))", details: nil))
      return
    }
    setExistsFlag(key, true)
    deleteItems(key: key, except: target)
    result(nil)
  }

  private func keychainUnavailableError() -> FlutterError {
    FlutterError(code: "SYSTEM_ERROR", message: "Could not read the Keychain", details: nil)
  }

  /// Authenticates via an explicit `LAContext` first, then passes that same
  /// (already-satisfied) context into the Keychain query via
  /// `kSecUseAuthenticationContext`. This is the supported way to control the
  /// prompt's text for a Keychain read — the alternative,
  /// `kSecUseOperationPrompt`, is deprecated since iOS 11 and in practice is
  /// ignored by Face ID on current iOS versions.
  private func readSecret(
    key: String, reason: String, allowDeviceCredential: Bool, result: @escaping FlutterResult
  ) {
    guard pending == nil else {
      result(authInProgressError())
      return
    }
    guard existsFlag(key) else {
      result(
        FlutterError(code: "NO_DATA", message: "No secret saved for key \"\(key)\"", details: nil))
      return
    }

    let context = promptContext(allowDeviceCredential: allowDeviceCredential)
    pending = PendingAuth(context: context, key: key, result: result)

    context.evaluatePolicy(policy(allowDeviceCredential: allowDeviceCredential), localizedReason: reason) {
      success, error in
      guard success else {
        DispatchQueue.main.async {
          guard self.claimPending(context) else { return }
          result(self.flutterError(forLAError: error))
        }
        return
      }

      guard let service = self.currentService(key) else {
        DispatchQueue.main.async {
          guard self.claimPending(context) else { return }
          result(self.keychainUnavailableError())
        }
        return
      }
      var query = self.baseQuery(key, service: service)
      query[kSecReturnData as String] = true
      query[kSecUseAuthenticationContext as String] = context

      DispatchQueue.global(qos: .userInitiated).async {
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        DispatchQueue.main.async {
          guard self.claimPending(context) else { return }
          switch status {
          case errSecSuccess:
            guard let data = item as? Data, let secret = String(data: data, encoding: .utf8) else {
              result(
                FlutterError(
                  code: "SYSTEM_ERROR", message: "Decoded secret was not valid UTF-8",
                  details: nil))
              return
            }
            result(secret)

          case errSecItemNotFound:
            // Another engine saved this key during the query: the item moved,
            // so there is nothing to clean up.
            guard self.currentService(key) == service else {
              result(
                FlutterError(
                  code: "SYSTEM_ERROR", message: "The secret was replaced while being read",
                  details: nil))
              return
            }
            // We believed it existed but the Keychain disagrees — biometric
            // enrollment changed and iOS dropped the protected item.
            self.deleteSecret(key: key)
            result(
              FlutterError(
                code: "KEY_INVALIDATED",
                message: "Biometric enrollment changed, vault entry invalidated",
                details: nil
              ))

          case errSecUserCanceled:
            result(
              FlutterError(
                code: "USER_CANCELLED", message: "User cancelled biometric prompt", details: nil))

          default:
            result(
              FlutterError(
                code: "SYSTEM_ERROR", message: "SecItemCopyMatching failed (\(status))",
                details: nil))
          }
        }
      }
    }
  }

  private func deleteSecret(key: String) {
    deleteItems(key: key, except: nil)
    SecItemDelete(baseQuery(key, service: pointerService) as CFDictionary)
    setExistsFlag(key, false)
  }

  private func deleteItems(key: String, except kept: String?) {
    for service in [keychainService] + slotServices where service != kept {
      SecItemDelete(baseQuery(key, service: service) as CFDictionary)
    }
  }

  /// Takes ownership of the pending call made with `context`. Returns `false`
  /// if it was already cancelled, in which case it must not be answered again.
  private func claimPending(_ context: LAContext) -> Bool {
    guard pending?.context === context else { return false }
    pending = nil
    return true
  }

  /// Fails the pending `saveSecret`/`readSecret` call right away, so a new one
  /// can start without waiting for the invalidated context's completion.
  /// Returns whether there was a call to cancel.
  @discardableResult
  private func cancelPending(message: String) -> Bool {
    guard let cancelled = pending else { return false }
    pending = nil
    cancelled.context.invalidate()
    cancelled.result(FlutterError(code: "USER_CANCELLED", message: message, details: nil))
    return true
  }

  private func flutterError(forLAError error: Error?) -> FlutterError {
    guard let laError = error as? LAError else {
      return FlutterError(code: "SYSTEM_ERROR", message: error?.localizedDescription, details: nil)
    }
    switch laError.code {
    case .userCancel, .appCancel, .systemCancel:
      return FlutterError(
        code: "USER_CANCELLED", message: laError.localizedDescription, details: nil)
    case .biometryLockout:
      return FlutterError(
        code: "LOCKED_OUT_PERMANENTLY", message: laError.localizedDescription, details: nil)
    case .authenticationFailed:
      return FlutterError(
        code: "AUTH_FAILED", message: laError.localizedDescription, details: nil)
    default:
      return FlutterError(code: "SYSTEM_ERROR", message: laError.localizedDescription, details: nil)
    }
  }
}
