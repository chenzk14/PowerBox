import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:shared_preferences/shared_preferences.dart';
import '../utils/express_parser.dart';
import '../services/express_storage.dart';
import '../pages/express/express_edit_page.dart';

/// 剪贴板快递信息检测服务
///
/// 在 App 启动/回到前台时检测剪贴板，识别到快递信息后弹出全屏弹窗，
/// 点击「立即新建」由调用方跳转新建页并预填。
/// 同一段剪贴板内容处理过一次（新建或忽略）后持久化记录，不再重复弹窗。
class ExpressClipboardService {
  static const String _handledKey = 'express_clipboard_handled_text';

  /// 防止启动与回到前台同时触发
  static bool _checking = false;

  /// 检测剪贴板并在识别到快递信息时弹窗。
  ///
  /// 返回用户选择「立即新建」时的解析结果；忽略或未识别返回 null。
  /// 调用方拿到非 null 结果后自行跳转新建页。
  static Future<ExpressParseResult?> checkAndPrompt(BuildContext context) async {
    if (_checking) return null;
    _checking = true;
    try {
      final data = await Clipboard.getData(Clipboard.kTextPlain);
      final text = data?.text?.trim() ?? '';
      if (text.isEmpty || !context.mounted) return null;

      // 同一段内容处理过一次后就不再弹窗
      final prefs = await SharedPreferences.getInstance();
      if (prefs.getString(_handledKey) == text) return null;

      final rules = await ExpressStorage.loadEnabledRules();
      final platforms = await ExpressStorage.loadEnabledPlatforms();
      final parsed = parseExpressTextWithRules(text, rules, platforms: platforms);

      // 至少识别到取件码或驿站才认为是快递信息
      if (parsed.code.isEmpty && parsed.station.isEmpty) return null;
      if (!context.mounted) return null;

      final action = await _showDialog(context, parsed);
      if (!context.mounted) return null;

      // 无论新建还是忽略，都记录该内容，之后不再弹窗
      await prefs.setString(_handledKey, text);

      return action == 'create' ? parsed : null;
    } catch (_) {
      return null;
    } finally {
      _checking = false;
    }
  }

  static Future<String?> _showDialog(BuildContext context, ExpressParseResult parsed) {
    return showDialog<String>(
      context: context,
      barrierDismissible: true,
      builder: (dialogContext) => Dialog(
        backgroundColor: Colors.white,
        insetPadding: const EdgeInsets.symmetric(horizontal: 24, vertical: 24),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(20, 20, 20, 16),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Container(
                    width: 36,
                    height: 36,
                    decoration: BoxDecoration(
                      color: const Color(0xFF333333).withValues(alpha: 0.08),
                      borderRadius: BorderRadius.circular(10),
                    ),
                    child: const Icon(
                      Icons.content_paste_go,
                      size: 20,
                      color: Color(0xFF333333),
                    ),
                  ),
                  const SizedBox(width: 12),
                  const Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        Text(
                          '检测到快递信息',
                          style: TextStyle(
                            fontSize: 17,
                            fontWeight: FontWeight.bold,
                            color: Color(0xFF333333),
                          ),
                        ),
                        SizedBox(height: 2),
                        Text(
                          '是否自动新建并填入以下内容？',
                          style: TextStyle(
                            fontSize: 12,
                            color: Color(0xFF8E8E93),
                          ),
                        ),
                      ],
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 16),
              Container(
                padding: const EdgeInsets.all(14),
                decoration: BoxDecoration(
                  color: const Color(0xFFF5F5F5),
                  borderRadius: BorderRadius.circular(12),
                  border: Border.all(color: const Color(0xFFE1E1E1)),
                ),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    if (parsed.source.isNotEmpty)
                      _buildInfoRow('来源', parsed.source),
                    if (parsed.code.isNotEmpty)
                      _buildInfoRow('取件码', parsed.code, highlight: true),
                    if (parsed.station.isNotEmpty)
                      _buildInfoRow('驿站', parsed.station),
                    if (parsed.phoneTail.isNotEmpty)
                      _buildInfoRow('手机尾号', parsed.phoneTail),
                    if (parsed.address.isNotEmpty)
                      _buildInfoRow('地址/备注', parsed.address),
                  ],
                ),
              ),
              const SizedBox(height: 16),
              Row(
                children: [
                  Expanded(
                    child: SizedBox(
                      height: 44,
                      child: OutlinedButton(
                        onPressed: () => Navigator.pop(dialogContext, 'ignore'),
                        style: OutlinedButton.styleFrom(
                          foregroundColor: const Color(0xFF333333),
                          side: const BorderSide(color: Color(0xFFE1E1E1)),
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(10),
                          ),
                        ),
                        child: const Text('忽略'),
                      ),
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: SizedBox(
                      height: 44,
                      child: ElevatedButton(
                        onPressed: () => Navigator.pop(dialogContext, 'create'),
                        style: ElevatedButton.styleFrom(
                          backgroundColor: const Color(0xFF333333),
                          foregroundColor: Colors.white,
                          elevation: 0,
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(10),
                          ),
                        ),
                        child: const Text(
                          '立即新建',
                          style: TextStyle(fontWeight: FontWeight.w600),
                        ),
                      ),
                    ),
                  ),
                ],
              ),
            ],
          ),
        ),
      ),
    );
  }

  static Widget _buildInfoRow(String label, String value, {bool highlight = false}) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 64,
            child: Text(
              label,
              style: const TextStyle(fontSize: 12, color: Color(0xFF8E8E93)),
            ),
          ),
          Expanded(
            child: Text(
              value,
              style: TextStyle(
                fontSize: highlight ? 18 : 14,
                fontWeight: highlight ? FontWeight.bold : FontWeight.w500,
                color: const Color(0xFF333333),
              ),
            ),
          ),
        ],
      ),
    );
  }

  /// 快捷入口：检测并弹窗，用户确认新建后直接打开新建页
  static Future<void> checkAndOpenEdit(BuildContext context) async {
    final parsed = await checkAndPrompt(context);
    if (parsed == null || !context.mounted) return;
    await Navigator.of(context).push(
      MaterialPageRoute(
        builder: (context) => ExpressEditPage(initialParseResult: parsed),
      ),
    );
  }
}
