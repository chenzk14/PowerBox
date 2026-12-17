import 'package:flutter/material.dart';
import '../../models/express_model.dart';
import '../../services/express_storage.dart';
import '../../utils/toast_util.dart';
import '../../widgets/circle_action_button.dart';
import '../../widgets/page_back_button.dart';

/// 快递来源平台跳转配置页
class ExpressPlatformsPage extends StatefulWidget {
  const ExpressPlatformsPage({super.key});

  @override
  State<ExpressPlatformsPage> createState() => _ExpressPlatformsPageState();
}

class _ExpressPlatformsPageState extends State<ExpressPlatformsPage> {
  List<ExpressPlatform> _platforms = [];
  bool _loading = true;
  bool _changed = false;

  @override
  void initState() {
    super.initState();
    _loadPlatforms();
  }

  Future<void> _loadPlatforms() async {
    final list = await ExpressStorage.loadPlatforms();
    if (!mounted) return;
    setState(() {
      _platforms = list;
      _loading = false;
    });
  }

  Future<void> _savePlatforms(List<ExpressPlatform> next) async {
    await ExpressStorage.savePlatforms(next);
    _changed = true;
    if (!mounted) return;
    setState(() => _platforms = next);
  }

  Future<void> _toggleEnabled(ExpressPlatform platform, bool enabled) async {
    final next = _platforms
        .map((p) => p.id == platform.id ? p.copyWith(enabled: enabled) : p)
        .toList();
    await _savePlatforms(next);
  }

  Future<void> _deletePlatform(ExpressPlatform platform) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('删除平台'),
        content: Text('确定要删除「${platform.name}」吗？'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('取消'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('删除', style: TextStyle(color: Colors.red)),
          ),
        ],
      ),
    );
    if (confirmed != true) return;

    final next = _platforms.where((p) => p.id != platform.id).toList();
    await _savePlatforms(next);
    if (mounted) showToast(context, '已删除');
  }

  Future<void> _resetDefaults() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('重置默认平台'),
        content: const Text('将恢复内置电商平台配置，已添加的自定义平台会被清除，确定继续吗？'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: const Text('取消'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(context, true),
            child: const Text('重置', style: TextStyle(color: Colors.red)),
          ),
        ],
      ),
    );
    if (confirmed != true) return;

    await ExpressStorage.resetPlatforms();
    _changed = true;
    await _loadPlatforms();
    if (mounted) showToast(context, '已恢复默认平台');
  }

  Future<void> _openEditDialog([ExpressPlatform? existing]) async {
    final nameController = TextEditingController(text: existing?.name ?? '');
    final pkgController = TextEditingController(text: existing?.packageName ?? '');
    final linkController = TextEditingController(text: existing?.deepLink ?? '');
    final kwController = TextEditingController(
      text: existing?.keywords.join(', ') ?? '',
    );
    bool enabled = existing?.enabled ?? true;

    final saved = await showDialog<bool>(
      context: context,
      builder: (context) => StatefulBuilder(
        builder: (context, setDialogState) => AlertDialog(
          title: Text(existing == null ? '新增平台' : '编辑平台'),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                TextField(
                  controller: nameController,
                  decoration: const InputDecoration(
                    labelText: '平台名称',
                    hintText: '如 淘宝、京东',
                  ),
                ),
                const SizedBox(height: 12),
                TextField(
                  controller: pkgController,
                  decoration: const InputDecoration(
                    labelText: '应用包名',
                    hintText: '如 com.taobao.taobao',
                  ),
                ),
                const SizedBox(height: 12),
                TextField(
                  controller: linkController,
                  decoration: const InputDecoration(
                    labelText: 'DeepLink（可选）',
                    hintText: '如 taobao://',
                  ),
                ),
                const SizedBox(height: 12),
                TextField(
                  controller: kwController,
                  decoration: const InputDecoration(
                    labelText: '自动识别关键词（逗号分隔）',
                    hintText: '如 淘宝, 天猫',
                  ),
                ),
                const SizedBox(height: 8),
                SwitchListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text('启用该平台', style: TextStyle(fontSize: 14)),
                  value: enabled,
                  activeTrackColor: const Color(0xFF333333),
                  onChanged: (v) => setDialogState(() => enabled = v),
                ),
              ],
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(context, false),
              child: const Text('取消'),
            ),
            TextButton(
              onPressed: () {
                if (nameController.text.trim().isEmpty) {
                  showToast(context, '请填写平台名称');
                  return;
                }
                Navigator.pop(context, true);
              },
              child: const Text('保存'),
            ),
          ],
        ),
      ),
    );

    if (saved != true) return;

    final name = nameController.text.trim();
    final pkg = pkgController.text.trim();
    final link = linkController.text.trim();
    final keywords = kwController.text
        .split(RegExp(r'[,，\s]+'))
        .map((e) => e.trim())
        .where((e) => e.isNotEmpty)
        .toList();

    final next = List<ExpressPlatform>.from(_platforms);
    if (existing == null) {
      next.add(
        ExpressPlatform(
          id: 'custom_${DateTime.now().microsecondsSinceEpoch}',
          name: name,
          packageName: pkg,
          deepLink: link,
          keywords: keywords,
          enabled: enabled,
          isBuiltin: false,
        ),
      );
    } else {
      final index = next.indexWhere((p) => p.id == existing.id);
      if (index != -1) {
        next[index] = existing.copyWith(
          name: name,
          packageName: pkg,
          deepLink: link,
          keywords: keywords,
          enabled: enabled,
        );
      }
    }

    await _savePlatforms(next);
    if (mounted) showToast(context, '已保存');
  }

  @override
  Widget build(BuildContext context) {
    return PopScope(
      canPop: false,
      onPopInvokedWithResult: (didPop, result) {
        if (didPop) return;
        Navigator.pop(context, _changed);
      },
      child: Scaffold(
        backgroundColor: const Color(0xFFF5F5F5),
        body: SafeArea(
          child: Column(
            children: [
              _buildHeader(),
              Expanded(child: _buildBody()),
            ],
          ),
        ),
        floatingActionButton: Padding(
          padding: const EdgeInsets.only(bottom: 16),
          child: CircleActionButton(
            onTap: () => _openEditDialog(),
            icon: Icons.add,
          ),
        ),
      ),
    );
  }

  Widget _buildHeader() {
    return Container(
      padding: const EdgeInsets.fromLTRB(20, 12, 20, 8),
      child: Row(
        children: [
          const PageBackButton(),
          const SizedBox(width: 12),
          const Expanded(
            child: Text(
              '平台跳转配置',
              style: TextStyle(
                fontSize: 20,
                fontWeight: FontWeight.bold,
                color: Color(0xFF333333),
              ),
            ),
          ),
          TextButton(
            onPressed: _resetDefaults,
            style: TextButton.styleFrom(
              foregroundColor: const Color(0xFF666666),
              padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
            ),
            child: const Text('重置', style: TextStyle(fontSize: 14)),
          ),
        ],
      ),
    );
  }

  Widget _buildBody() {
    if (_loading) {
      return const Center(child: CircularProgressIndicator());
    }

    return ListView(
      padding: const EdgeInsets.fromLTRB(20, 8, 20, 96),
      children: [
        Container(
          padding: const EdgeInsets.all(14),
          decoration: BoxDecoration(
            color: Colors.white,
            borderRadius: BorderRadius.circular(12),
            border: Border.all(color: const Color(0xFFE1E1E1)),
          ),
          child: const Text(
            '点击快递卡片上的来源标签时，会优先尝试 DeepLink 直达目标应用；若链接失效，将自动降级打开该应用主界面。',
            style: TextStyle(
              fontSize: 12,
              height: 1.5,
              color: Color(0xFF8E8E93),
            ),
          ),
        ),
        const SizedBox(height: 12),
        ..._platforms.map(_buildPlatformCard),
      ],
    );
  }

  Widget _buildPlatformCard(ExpressPlatform platform) {
    return Container(
      margin: const EdgeInsets.only(bottom: 10),
      decoration: BoxDecoration(
        color: Colors.white,
        borderRadius: BorderRadius.circular(12),
        border: Border.all(color: const Color(0xFFE1E1E1)),
      ),
      child: InkWell(
        borderRadius: BorderRadius.circular(12),
        onTap: () => _openEditDialog(platform),
        onLongPress: () => _deletePlatform(platform),
        child: Padding(
          padding: const EdgeInsets.fromLTRB(16, 12, 8, 12),
          child: Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Row(
                      children: [
                        Text(
                          platform.name,
                          style: const TextStyle(
                            fontSize: 16,
                            fontWeight: FontWeight.w600,
                            color: Color(0xFF333333),
                          ),
                        ),
                        if (platform.isBuiltin) ...[
                          const SizedBox(width: 8),
                          Container(
                            padding: const EdgeInsets.symmetric(
                              horizontal: 6,
                              vertical: 2,
                            ),
                            decoration: BoxDecoration(
                              color: const Color(0xFFF0F0F0),
                              borderRadius: BorderRadius.circular(4),
                            ),
                            child: const Text(
                              '内置',
                              style: TextStyle(
                                fontSize: 10,
                                color: Color(0xFF8E8E93),
                              ),
                            ),
                          ),
                        ],
                      ],
                    ),
                    const SizedBox(height: 4),
                    Text(
                      platform.packageName.isEmpty
                          ? '未配置包名'
                          : platform.packageName,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontSize: 12,
                        color: Color(0xFF8E8E93),
                      ),
                    ),
                    if (platform.deepLink.isNotEmpty) ...[
                      const SizedBox(height: 2),
                      Text(
                        platform.deepLink,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(
                          fontSize: 11,
                          color: Color(0xFFAEAEB2),
                        ),
                      ),
                    ],
                  ],
                ),
              ),
              Switch(
                value: platform.enabled,
                activeTrackColor: const Color(0xFF333333),
                onChanged: (v) => _toggleEnabled(platform, v),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
