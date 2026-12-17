import 'dart:convert';

import 'package:encrypt/encrypt.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// 一组 AES-256 密钥与 IV。
class SecretKeys {
  final Key key;
  final IV iv;

  const SecretKeys({required this.key, required this.iv});
}

/// 本地加密密钥的存放位置。
///
/// - 新版本：AES key / IV 存放在 Android Keystore（flutter_secure_storage），
///   不再和密文一起明文躺在 SharedPreferences 里；
/// - 旧版本：key / IV 存在 SharedPreferences，首次读取时自动迁移到 Keystore，
///   写入成功后才删除旧值；
/// - 万一设备上的安全存储不可用，退回旧位置保存，保证已有数据仍然能解开。
class SecretKeyStore {
  SecretKeyStore._();

  static const FlutterSecureStorage _secure = FlutterSecureStorage(
    aOptions: AndroidOptions(encryptedSharedPreferences: true),
  );

  /// 进程内密钥缓存：flutter_secure_storage（Keystore）读取要走平台通道，
  /// 单次几十到上百毫秒。密钥在一次运行内不会变，缓存后加解密操作即可秒级完成。
  static final Map<String, SecretKeys> _cache = {};

  /// 读取指定命名空间的密钥；缺失时生成，旧位置有值则先迁移。
  static Future<SecretKeys> loadOrCreate({
    required String namespace,
    required String legacyKeyPref,
    required String legacyIvPref,
  }) async {
    final cached = _cache[namespace];
    if (cached != null) return cached;

    final keys = await _loadFromStorage(
      namespace: namespace,
      legacyKeyPref: legacyKeyPref,
      legacyIvPref: legacyIvPref,
    );
    _cache[namespace] = keys;
    return keys;
  }

  static Future<SecretKeys> _loadFromStorage({
    required String namespace,
    required String legacyKeyPref,
    required String legacyIvPref,
  }) async {
    final secureKeyName = _secureName(namespace, 'key');
    final secureIvName = _secureName(namespace, 'iv');

    String? keyBase64;
    String? ivBase64;
    var secureAvailable = true;

    try {
      keyBase64 = await _secure.read(key: secureKeyName);
      ivBase64 = await _secure.read(key: secureIvName);
    } catch (e) {
      secureAvailable = false;
      print('安全存储不可用，退回 SharedPreferences: $e');
    }

    final prefs = await SharedPreferences.getInstance();
    final hasLegacy = prefs.getString(legacyKeyPref) != null ||
        prefs.getString(legacyIvPref) != null;

    if (!_isValidKey(keyBase64) || !_isValidIv(ivBase64)) {
      // 优先沿用旧位置里的密钥，避免迁移时换密钥导致旧密文解不开
      if (_isValidKey(prefs.getString(legacyKeyPref)) &&
          _isValidIv(prefs.getString(legacyIvPref))) {
        keyBase64 = prefs.getString(legacyKeyPref);
        ivBase64 = prefs.getString(legacyIvPref);
      } else {
        keyBase64 = base64.encode(Key.fromSecureRandom(32).bytes);
        ivBase64 = base64.encode(IV.fromSecureRandom(16).bytes);
      }

      if (secureAvailable) {
        try {
          await _secure.write(key: secureKeyName, value: keyBase64!);
          await _secure.write(key: secureIvName, value: ivBase64!);
        } catch (e) {
          secureAvailable = false;
          print('写入安全存储失败，退回 SharedPreferences: $e');
        }
      }

      if (!secureAvailable) {
        // 保底：继续用旧位置，至少现有数据还能解开
        await prefs.setString(legacyKeyPref, keyBase64!);
        await prefs.setString(legacyIvPref, ivBase64!);
      }
    } else if (hasLegacy) {
      // 已在安全存储里，清掉旧的明文副本
      await prefs.remove(legacyKeyPref);
      await prefs.remove(legacyIvPref);
    }

    return SecretKeys(
      key: Key(base64.decode(keyBase64!)),
      iv: IV(base64.decode(ivBase64!)),
    );
  }

  /// 导入备份时把备份里的 key / iv 覆盖到本机。
  /// 写入安全存储失败时退回 SharedPreferences，保证导入后仍可解密。
  static Future<void> importKeys({
    required String namespace,
    required String keyBase64,
    required String ivBase64,
    required String legacyKeyPref,
    required String legacyIvPref,
  }) async {
    final prefs = await SharedPreferences.getInstance();
    try {
      await _secure.write(key: _secureName(namespace, 'key'), value: keyBase64);
      await _secure.write(key: _secureName(namespace, 'iv'), value: ivBase64);
      await prefs.remove(legacyKeyPref);
      await prefs.remove(legacyIvPref);
    } catch (e) {
      print('写入安全存储失败，密钥退回 SharedPreferences: $e');
      await prefs.setString(legacyKeyPref, keyBase64);
      await prefs.setString(legacyIvPref, ivBase64);
    }
    // 覆盖了密钥，必须让缓存失效，否则旧密钥还在内存里解不开新密文
    _cache.remove(namespace);
  }

  static Future<void> clear({required String namespace}) async {
    try {
      await _secure.delete(key: _secureName(namespace, 'key'));
      await _secure.delete(key: _secureName(namespace, 'iv'));
    } catch (e) {
      print('清理安全存储失败: $e');
    }
    _cache.remove(namespace);
  }

  static String _secureName(String namespace, String suffix) {
    return 'powerbox_${namespace}_aes_$suffix';
  }

  static bool _isValidKey(String? value) => _tryDecode(value)?.length == 32;

  static bool _isValidIv(String? value) => _tryDecode(value)?.length == 16;

  static List<int>? _tryDecode(String? value) {
    if (value == null || value.isEmpty) return null;
    try {
      return base64.decode(value);
    } catch (_) {
      return null;
    }
  }
}
