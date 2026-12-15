import 'dart:convert';
import 'package:encrypt/encrypt.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../models/password_model.dart';
import 'secret_key_store.dart';

class PasswordStorage {
  static const String _passwordsKey = 'password_entries';
  // 旧版本把 key / iv 放在这里，首次启动时会迁移到 Android Keystore
  static const String _encryptionKeyKey = 'encryption_key';
  static const String _encryptionIvKey = 'encryption_iv';

  static late Encrypter _encrypter;
  static late IV _iv;

  /// 最近一次 loadPasswords 是否解密失败。
  /// 解密失败时绝不能把空列表写回，否则会覆盖原密文导致数据永久丢失。
  static bool _loadFailed = false;

  static Future<void> _initialize() async {
    final keys = await SecretKeyStore.loadOrCreate(
      namespace: 'password',
      legacyKeyPref: _encryptionKeyKey,
      legacyIvPref: _encryptionIvKey,
    );

    _iv = keys.iv;
    _encrypter = Encrypter(AES(keys.key, mode: AESMode.cbc));
  }

  static Future<List<PasswordEntry>> loadPasswords() async {
    await _initialize();
    
    final prefs = await SharedPreferences.getInstance();
    final encryptedData = prefs.getString(_passwordsKey);
    
    if (encryptedData == null || encryptedData.isEmpty) {
      _loadFailed = false;
      return [];
    }
    
    try {
      final encrypted = Encrypted(base64.decode(encryptedData));
      final decrypted = _encrypter.decrypt(encrypted, iv: _iv);
      final jsonData = json.decode(decrypted) as List<dynamic>;
      
      _loadFailed = false;
      return jsonData.map((e) => PasswordEntry.fromJson(e)).toList();
    } catch (e) {
      print('解密密码数据失败: $e');
      _loadFailed = true;
      return [];
    }
  }

  static Future<void> savePasswords(List<PasswordEntry> passwords) async {
    // 上一步加载失败时禁止保存，避免用空列表覆盖仍然完好的密文
    if (_loadFailed) {
      throw Exception('密码数据未能解密，为避免覆盖原始数据已阻止保存');
    }
    await _initialize();
    
    final prefs = await SharedPreferences.getInstance();
    final jsonData = passwords.map((e) => e.toJson()).toList();
    final jsonString = json.encode(jsonData);
    
    final encrypted = _encrypter.encrypt(jsonString, iv: _iv);
    final encryptedBase64 = base64.encode(encrypted.bytes);
    
    await prefs.setString(_passwordsKey, encryptedBase64);
  }

  static Future<void> addPassword(PasswordEntry entry) async {
    final passwords = await loadPasswords();
    passwords.add(entry);
    await savePasswords(passwords);
  }

  static Future<void> updatePassword(PasswordEntry entry) async {
    final passwords = await loadPasswords();
    final index = passwords.indexWhere((e) => e.id == entry.id);
    if (index != -1) {
      passwords[index] = entry;
      await savePasswords(passwords);
    }
  }

  static Future<void> deletePassword(String id) async {
    final passwords = await loadPasswords();
    passwords.removeWhere((e) => e.id == id);
    await savePasswords(passwords);
  }

  static Future<void> clearAll() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.remove(_passwordsKey);
    _loadFailed = false;
  }

  /// 导出解密后的密码明文 JSON。
  /// 仅供备份流程用用户口令重新加密，不要直接写盘。
  static Future<String> exportPlainJson() async {
    await _initialize();

    final prefs = await SharedPreferences.getInstance();
    final encryptedData = prefs.getString(_passwordsKey);
    if (encryptedData == null || encryptedData.isEmpty) {
      return '[]';
    }

    final encrypted = Encrypted(base64.decode(encryptedData));
    return _encrypter.decrypt(encrypted, iv: _iv);
  }

  /// 用本机密钥重新加密导入的密码明文 JSON。
  static Future<void> importPlainJson(String plainJson) async {
    // 先校验格式，避免把损坏的数据写进存储
    final decoded = json.decode(plainJson);
    if (decoded is! List) {
      throw Exception('密码数据格式不正确');
    }

    await _initialize();

    final prefs = await SharedPreferences.getInstance();
    final encrypted = _encrypter.encrypt(plainJson, iv: _iv);
    await prefs.setString(_passwordsKey, base64.encode(encrypted.bytes));
    _loadFailed = false;
  }

  /// 兼容旧版备份（v2：密码密文 + 明文 key/iv）。
  /// 密钥会先迁移到 Android Keystore，再写入密文。
  static Future<void> importPasswordData(Map<String, dynamic> data) async {
    final passwordPayload = (data['passwords'] ?? '').toString();
    final keyBase64 = (data['encryptionKey'] ?? '').toString();
    final ivBase64 = (data['encryptionIv'] ?? '').toString();

    // 有密码数据时必须带完整的 32 字节密钥和 16 字节 IV，
    // 否则覆盖后会得到无法解密的数据，不如直接拒绝导入。
    if (passwordPayload.isNotEmpty) {
      final keyBytes = _tryDecodeBase64(keyBase64);
      final ivBytes = _tryDecodeBase64(ivBase64);
      if (keyBytes == null || keyBytes.length != 32) {
        throw Exception('备份文件缺少有效的密码密钥，已取消导入密码数据');
      }
      if (ivBytes == null || ivBytes.length != 16) {
        throw Exception('备份文件缺少有效的密码偏移量，已取消导入密码数据');
      }
    }

    if (passwordPayload.isNotEmpty) {
      await SecretKeyStore.importKeys(
        namespace: 'password',
        keyBase64: keyBase64,
        ivBase64: ivBase64,
        legacyKeyPref: _encryptionKeyKey,
        legacyIvPref: _encryptionIvKey,
      );
    } else {
      await _initialize();
    }

    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_passwordsKey, passwordPayload);
    _loadFailed = false;
  }

  static List<int>? _tryDecodeBase64(String value) {
    if (value.isEmpty) return null;
    try {
      return base64.decode(value);
    } catch (_) {
      return null;
    }
  }
}
