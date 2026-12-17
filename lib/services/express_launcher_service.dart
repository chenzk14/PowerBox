import 'package:flutter/services.dart';
import '../models/express_model.dart';

/// 跳转结果状态
enum ExpressLaunchStatus {
  /// 通过 DeepLink 打开
  deeplink,

  /// 降级为打开 App 主界面
  main,

  /// 未安装目标 App
  notInstalled,

  /// 未配置包名
  invalid,

  /// 调用异常
  error,
}

class ExpressLaunchResult {
  final ExpressLaunchStatus status;
  final String message;

  const ExpressLaunchResult(this.status, this.message);
}

/// 快递来源平台跳转服务
class ExpressLauncherService {
  static const MethodChannel _channel = MethodChannel('com.powerbox.app/express');

  /// 尝试打开指定快递来源平台 App（三级降级：DeepLink -> 主界面 -> 未安装提示）
  static Future<ExpressLaunchResult> openPlatform(ExpressPlatform platform) async {
    final packageName = platform.packageName.trim();
    final deepLink = platform.deepLink.trim();

    if (packageName.isEmpty) {
      return const ExpressLaunchResult(
        ExpressLaunchStatus.invalid,
        '未配置应用包名，请在平台跳转配置中填写',
      );
    }

    try {
      final result = await _channel.invokeMapMethod<String, dynamic>(
        'openExpressApp',
        {
          'packageName': packageName,
          'deepLink': deepLink,
        },
      );

      final status = result?['status']?.toString();
      switch (status) {
        case 'deeplink':
          return ExpressLaunchResult(
            ExpressLaunchStatus.deeplink,
            '正在打开${platform.name}',
          );
        case 'main':
          return ExpressLaunchResult(
            ExpressLaunchStatus.main,
            '已打开${platform.name}主界面',
          );
        case 'not_installed':
          return ExpressLaunchResult(
            ExpressLaunchStatus.notInstalled,
            '未安装${platform.name}',
          );
        case 'invalid':
          return ExpressLaunchResult(
            ExpressLaunchStatus.invalid,
            result?['message']?.toString() ?? '未配置应用包名',
          );
        default:
          return const ExpressLaunchResult(
            ExpressLaunchStatus.error,
            '跳转失败',
          );
      }
    } on PlatformException catch (e) {
      return ExpressLaunchResult(
        ExpressLaunchStatus.error,
        '跳转失败: ${e.message ?? e.code}',
      );
    } catch (e) {
      return ExpressLaunchResult(
        ExpressLaunchStatus.error,
        '跳转失败: $e',
      );
    }
  }
}
