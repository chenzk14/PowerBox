import 'dart:convert';
import 'package:flutter/services.dart';
import '../models/express_model.dart';
import 'express_storage.dart';

/// 快递桌面小组件数据同步服务
class ExpressWidgetService {
  static const MethodChannel _channel = MethodChannel('com.powerbox.app/express');

  /// 从当前快递列表与平台配置构建摘要，并推送给原生桌面小组件
  static Future<void> syncFromEntries(
    List<ExpressEntry> entries, {
    List<ExpressPlatform>? platforms,
  }) async {
    try {
      final enabledPlatforms = platforms ?? await ExpressStorage.loadEnabledPlatforms();
      final platformMap = <String, ExpressPlatform>{
        for (final p in enabledPlatforms) p.name: p,
      };

      final pending = entries.where((e) => !e.isPicked).take(3).map((entry) {
        final source = entry.source.trim();
        final platform = source.isNotEmpty ? platformMap[source] : null;
        return {
          'code': entry.code.trim(),
          'name': entry.name.trim(),
          'station': entry.station.trim(),
          'source': source,
          'packageName': platform?.packageName ?? '',
          'deepLink': platform?.deepLink ?? '',
        };
      }).toList();

      await _channel.invokeMethod('updateExpressWidget', {
        'itemsJson': json.encode(pending),
      });
    } catch (_) {
      // 静默忽略小组件同步异常，不影响主流程
    }
  }

  /// 主动读取本地快递数据并刷新小组件（如启动时或平台配置变更时）
  static Future<void> refresh() async {
    try {
      final entries = await ExpressStorage.loadEntries();
      await syncFromEntries(entries);
    } catch (_) {
      // 静默忽略
    }
  }
}
