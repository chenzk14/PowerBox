import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:encrypt/encrypt.dart';

/// 备份口令加密。
///
/// 密码数据在写入备份文件前，用用户口令经 PBKDF2-HMAC-SHA256 派生的
/// 256 位密钥做 AES-256-CBC 加密。备份文件里只保存 salt / iv / 密文，
/// 不保存密钥，因此拿到文件但没有口令无法还原密码。
class BackupCrypto {
  BackupCrypto._();

  static const int _iterations = 100000;
  static const int _saltLength = 16;

  /// 加密明文，返回可直接写进备份 JSON 的 Map。
  static Map<String, dynamic> encrypt(String plainText, String password) {
    final salt = _randomBytes(_saltLength);
    final iv = IV.fromSecureRandom(16);
    final key = Key(
      _pbkdf2(utf8.encode(password), salt, _iterations, 32),
    );
    final encrypter = Encrypter(AES(key, mode: AESMode.cbc));
    final encrypted = encrypter.encrypt(plainText, iv: iv);

    return {
      'alg': 'aes-256-cbc/pbkdf2-sha256',
      'iterations': _iterations,
      'salt': base64.encode(salt),
      'iv': base64.encode(iv.bytes),
      'data': base64.encode(encrypted.bytes),
    };
  }

  /// 用口令解密；口令错误或数据损坏都会抛异常。
  static String decrypt(Map<String, dynamic> payload, String password) {
    final iterations =
        (payload['iterations'] as num?)?.toInt() ?? _iterations;
    final salt = base64.decode(payload['salt'].toString());
    final iv = IV(base64.decode(payload['iv'].toString()));
    final data = base64.decode(payload['data'].toString());

    final key = Key(_pbkdf2(utf8.encode(password), salt, iterations, 32));
    final encrypter = Encrypter(AES(key, mode: AESMode.cbc));
    return encrypter.decrypt(Encrypted(data), iv: iv);
  }

  /// 判断 JSON 里的对象是否是本类生成的加密块。
  static bool isEncryptedPayload(dynamic value) {
    return value is Map &&
        value['salt'] != null &&
        value['iv'] != null &&
        value['data'] != null;
  }

  static Uint8List _randomBytes(int length) {
    final random = Random.secure();
    return Uint8List.fromList(
      List<int>.generate(length, (_) => random.nextInt(256)),
    );
  }

  /// PBKDF2-HMAC-SHA256（RFC 2898）。
  static Uint8List _pbkdf2(
    List<int> password,
    List<int> salt,
    int iterations,
    int keyLength,
  ) {
    final hmac = Hmac(sha256, password);
    final blockCount = (keyLength / 32).ceil();
    final derived = Uint8List(blockCount * 32);

    for (var block = 1; block <= blockCount; block++) {
      final blockSeed = Uint8List(salt.length + 4)
        ..setRange(0, salt.length, salt)
        ..setRange(salt.length, salt.length + 4, [
          (block >> 24) & 0xff,
          (block >> 16) & 0xff,
          (block >> 8) & 0xff,
          block & 0xff,
        ]);

      var u = Uint8List.fromList(hmac.convert(blockSeed).bytes);
      final t = Uint8List.fromList(u);

      for (var i = 1; i < iterations; i++) {
        u = Uint8List.fromList(hmac.convert(u).bytes);
        for (var j = 0; j < t.length; j++) {
          t[j] ^= u[j];
        }
      }

      derived.setRange((block - 1) * 32, block * 32, t);
    }

    return Uint8List.sublistView(derived, 0, keyLength);
  }
}
