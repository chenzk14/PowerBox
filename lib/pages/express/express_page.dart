import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../../models/express_model.dart';
import '../../services/express_clipboard_service.dart';
import '../../services/express_launcher_service.dart';
import '../../services/express_storage.dart';
import '../../utils/express_parser.dart';
import '../../utils/toast_util.dart';
import '../../widgets/circle_action_button.dart';
import '../../widgets/page_back_button.dart';
import '../../widgets/swipe_card.dart';
import 'express_edit_page.dart';

/// 快递管理：查看取件码与收货地址，支持来源筛选、平台一键跳转与剪贴板智能导入
class ExpressPage extends StatefulWidget {
  const ExpressPage({super.key});

  /// 当前是否有快递页处于打开状态，用于快捷方式重复跳转去重
  static int _visibleCount = 0;
  static bool get isVisible => _visibleCount > 0;

  @override
  State<ExpressPage> createState() => _ExpressPageState();
}

class _ExpressPageState extends State<ExpressPage> with WidgetsBindingObserver {
  List<ExpressEntry> _entries = [];
  Map<String, ExpressPlatform> _platformByName = {};
  bool _loading = true;

  /// 当前选中的来源筛选（null 表示全部）
  String? _selectedSourceFilter;

  /// 已展开的卡片 id（只展开一个，和密码管理一致）
  final Set<String> _expandedIds = {};

  @override
  void initState() {
    super.initState();
    ExpressPage._visibleCount++;
    WidgetsBinding.instance.addObserver(this);
    _loadEntries();
    _checkClipboardForExpress();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    ExpressPage._visibleCount--;
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _checkClipboardForExpress();
    }
  }

  Future<void> _loadEntries() async {
    final results = await Future.wait([
      ExpressStorage.loadEntries(),
      ExpressStorage.loadEnabledPlatforms(),
    ]);
    final entries = results[0] as List<ExpressEntry>;
    final platforms = results[1] as List<ExpressPlatform>;
    if (!mounted) return;

    final platformMap = <String, ExpressPlatform>{
      for (final p in platforms) p.name: p,
    };

    setState(() {
      _entries = entries;
      _platformByName = platformMap;
      _loading = false;
      // 如果当前筛选的来源已不存在，重置为全部
      if (_selectedSourceFilter != null &&
          !entries.any((e) => e.source.trim() == _selectedSourceFilter)) {
        _selectedSourceFilter = null;
      }
    });
  }

  Future<void> _checkClipboardForExpress() async {
    if (!mounted) return;
    final parsed = await ExpressClipboardService.checkAndPrompt(context);
    if (parsed != null && mounted) {
      await _openEdit(null, parsed);
    }
  }

  Future<void> _openEdit([
    ExpressEntry? entry,
    ExpressParseResult? initialParseResult,
  ]) async {
    final changed = await Navigator.push<bool>(
      context,
      MaterialPageRoute(
        builder: (context) => ExpressEditPage(
          entry: entry,
          initialParseResult: initialParseResult,
        ),
      ),
    );
    if (changed == true) {
      await _loadEntries();
    }
  }

  Future<void> _copyCode(ExpressEntry entry) async {
    if (entry.code.trim().isEmpty) {
      showToast(context, '还没有填写取件码');
      return;
    }
    await Clipboard.setData(ClipboardData(text: entry.code.trim()));
    if (!mounted) return;
    showToast(context, '取件码已复制');
  }

  Future<void> _copyFullInfo(ExpressEntry entry) async {
    final parts = <String>[];
    if (entry.station.trim().isNotEmpty) parts.add(entry.station.trim());
    if (entry.code.trim().isNotEmpty) parts.add('取件码: ${entry.code.trim()}');
    if (entry.phoneTail.trim().isNotEmpty) {
      parts.add('尾号${entry.phoneTail.trim()}');
    }
    if (parts.isEmpty) {
      showToast(context, '暂无可复制的取件信息');
      return;
    }
    await Clipboard.setData(ClipboardData(text: parts.join(' ')));
    if (!mounted) return;
    showToast(context, '完整取件信息已复制');
  }

  Future<void> _openSourceApp(String sourceName) async {
    final platform = _platformByName[sourceName.trim()];
    if (platform == null) {
      if (mounted) {
        showToast(context, '未配置「$sourceName」的跳转信息');
      }
      return;
    }

    final res = await ExpressLauncherService.openPlatform(platform);
    if (!mounted) return;
    showToast(context, res.message);
  }

  /// 右滑编辑、左滑删除、点击展开：和密码管理卡片交互一致。
  Future<void> _deleteEntry(ExpressEntry entry) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('删除记录'),
        content: const Text('确定要删除这条快递记录吗？'),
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

    try {
      await ExpressStorage.deleteEntry(entry.id);
      await _loadEntries();
      if (!mounted) return;
      showToast(context, '已删除');
    } catch (e) {
      if (!mounted) return;
      showToast(context, '删除失败: $e');
    }
  }

  /// 展开/收起某张卡片，同时只保留一个展开（和密码管理一致）
  void _toggleExpand(String id) {
    setState(() {
      if (_expandedIds.contains(id)) {
        _expandedIds.remove(id);
      } else {
        _expandedIds.clear();
        _expandedIds.add(id);
      }
    });
  }

  List<String> _availableSources() {
    final seen = <String>{};
    final list = <String>[];
    for (final entry in _entries) {
      final s = entry.source.trim();
      if (s.isNotEmpty && seen.add(s)) {
        list.add(s);
      }
    }
    return list;
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: const Color(0xFFF5F5F5),
      body: SafeArea(
        child: Column(
          children: [
            _buildHeader(),
            if (!_loading && _availableSources().isNotEmpty)
              _buildSourceFilterBar(),
            Expanded(child: _buildBody()),
          ],
        ),
      ),
      // 与密码管理一样右下角悬浮添加按钮；快递页没有底部导航栏，不用上移
      floatingActionButton: Padding(
        padding: const EdgeInsets.only(bottom: 16),
        child: CircleActionButton(
          onTap: () => _openEdit(),
          icon: Icons.add,
        ),
      ),
    );
  }

  Widget _buildHeader() {
    return Container(
      padding: const EdgeInsets.fromLTRB(20, 12, 20, 0),
      child: const Row(
        children: [
          PageBackButton(),
          SizedBox(width: 12),
          Expanded(
            child: Text(
              '快递管理',
              style: TextStyle(
                fontSize: 20,
                fontWeight: FontWeight.bold,
                color: Color(0xFF333333),
              ),
            ),
          ),
        ],
      ),
    );
  }

  /// 来源快速筛选栏
  Widget _buildSourceFilterBar() {
    final sources = _availableSources();
    return Container(
      height: 44,
      margin: const EdgeInsets.only(top: 8),
      child: ListView(
        scrollDirection: Axis.horizontal,
        padding: const EdgeInsets.symmetric(horizontal: 20),
        children: [
          _buildFilterChip(
            label: '全部',
            selected: _selectedSourceFilter == null,
            onTap: () => setState(() => _selectedSourceFilter = null),
          ),
          ...sources.map(
            (source) => _buildFilterChip(
              label: source,
              selected: _selectedSourceFilter == source,
              onTap: () => setState(() => _selectedSourceFilter = source),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildFilterChip({
    required String label,
    required bool selected,
    required VoidCallback onTap,
  }) {
    return Padding(
      padding: const EdgeInsets.only(right: 8),
      child: GestureDetector(
        onTap: onTap,
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 6),
          decoration: BoxDecoration(
            color: selected ? const Color(0xFF333333) : Colors.white,
            borderRadius: BorderRadius.circular(16),
            border: Border.all(
              color: selected
                  ? const Color(0xFF333333)
                  : const Color(0xFFE1E1E1),
            ),
          ),
          child: Center(
            child: Text(
              label,
              style: TextStyle(
                fontSize: 13,
                fontWeight: selected ? FontWeight.w600 : FontWeight.normal,
                color: selected ? Colors.white : const Color(0xFF333333),
              ),
            ),
          ),
        ),
      ),
    );
  }

  Widget _buildBody() {
    if (_loading) {
      return const Center(child: CircularProgressIndicator());
    }

    if (_entries.isEmpty) {
      return _buildEmptyView();
    }

    final filtered = _selectedSourceFilter == null
        ? _entries
        : _entries
            .where((e) => e.source.trim() == _selectedSourceFilter)
            .toList();

    if (filtered.isEmpty) {
      return Center(
        child: Text(
          '暂无「$_selectedSourceFilter」的快递记录',
          style: const TextStyle(fontSize: 14, color: Color(0xFF999999)),
        ),
      );
    }

    final pending = filtered.where((e) => !e.isPicked).toList();
    final picked = filtered.where((e) => e.isPicked).toList();

    return RefreshIndicator(
      onRefresh: _loadEntries,
      child: ListView(
        // 没有底部导航，底部留常规边距即可
        padding: const EdgeInsets.fromLTRB(20, 8, 20, 88),
        children: [
          if (pending.isNotEmpty) ...[
            if (picked.isNotEmpty) ...[
              _buildSectionHeader('待取件', pending.length),
              const SizedBox(height: 8),
            ],
            ...pending.map(_buildEntryCard),
          ],
          if (picked.isNotEmpty) ...[
            if (pending.isNotEmpty) const SizedBox(height: 12),
            _buildSectionHeader('已取件', picked.length),
            const SizedBox(height: 8),
            ...picked.map(_buildEntryCard),
          ],
        ],
      ),
    );
  }

  Widget _buildSectionHeader(String title, int count) {
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 4),
      child: Row(
        children: [
          Text(
            title,
            style: const TextStyle(
              fontSize: 13,
              fontWeight: FontWeight.w600,
              color: Color(0xFF8E8E93),
            ),
          ),
          const SizedBox(width: 6),
          Text(
            '$count',
            style: const TextStyle(
              fontSize: 12,
              color: Color(0xFFAEAEB2),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildEmptyView() {
    return Center(
      child: Column(
        mainAxisAlignment: MainAxisAlignment.center,
        children: [
          Container(
            width: 80,
            height: 80,
            decoration: BoxDecoration(
              color: const Color(0xFF333333).withValues(alpha: 0.06),
              shape: BoxShape.circle,
            ),
            child: const Icon(
              Icons.local_shipping_outlined,
              size: 36,
              color: Color(0xFF333333),
            ),
          ),
          const SizedBox(height: 16),
          const Text(
            '还没有快递记录',
            style: TextStyle(
              fontSize: 16,
              fontWeight: FontWeight.w600,
              color: Color(0xFF333333),
            ),
          ),
          const SizedBox(height: 8),
          const Text(
            '点击右下角 + 添加，或复制短信后一键识别',
            style: TextStyle(
              fontSize: 12,
              color: Color(0xFF999999),
            ),
          ),
        ],
      ),
    );
  }

  Widget _buildEntryCard(ExpressEntry entry) {
    final isExpanded = _expandedIds.contains(entry.id);
    final source = entry.source.trim();

    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Opacity(
        opacity: entry.isPicked ? 0.6 : 1,
        child: SwipeCard(
          key: ValueKey(entry.id),
          onEdit: () => _openEdit(entry),
          onDelete: () => _deleteEntry(entry),
          child: Container(
            padding: EdgeInsets.zero,
            decoration: BoxDecoration(
              color: Colors.white,
              borderRadius: BorderRadius.circular(12),
              border: Border.all(color: const Color(0xFFE1E1E1)),
            ),
            child: Material(
              color: Colors.transparent,
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Padding(
                    padding: const EdgeInsets.all(16),
                    child: Row(
                      children: [
                        Expanded(
                          child: InkWell(
                            borderRadius: BorderRadius.circular(8),
                            onTap: () => _toggleExpand(entry.id),
                            child: Column(
                              crossAxisAlignment: CrossAxisAlignment.start,
                              children: [
                                Row(
                                  children: [
                                    Expanded(child: _buildPickCodeText(entry)),
                                    if (source.isNotEmpty) ...[
                                      const SizedBox(width: 8),
                                      _buildSourceBadge(source),
                                    ],
                                  ],
                                ),
                                const SizedBox(height: 2),
                                Text(
                                  _captionOf(entry),
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: const TextStyle(
                                    fontSize: 13,
                                    color: Color(0xFF999999),
                                  ),
                                ),
                              ],
                            ),
                          ),
                        ),
                        const SizedBox(width: 4),
                        InkWell(
                          onTap: () => _toggleExpand(entry.id),
                          borderRadius: BorderRadius.circular(12),
                          child: Padding(
                            padding: const EdgeInsets.all(4),
                            child: AnimatedRotation(
                              turns: isExpanded ? 0.5 : 0,
                              duration: const Duration(milliseconds: 300),
                              child: const Icon(
                                Icons.keyboard_arrow_down,
                                color: Color(0xFF999999),
                                size: 24,
                              ),
                            ),
                          ),
                        ),
                      ],
                    ),
                  ),
                  AnimatedCrossFade(
                    firstChild: const SizedBox.shrink(),
                    secondChild: _buildDetailSection(entry),
                    crossFadeState: isExpanded
                        ? CrossFadeState.showSecond
                        : CrossFadeState.showFirst,
                    duration: const Duration(milliseconds: 300),
                    sizeCurve: Curves.easeInOut,
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  /// 来源标签：点击直接跳转对应电商 App
  Widget _buildSourceBadge(String source) {
    final canLaunch = _platformByName.containsKey(source);
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: () => _openSourceApp(source),
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 4),
        decoration: BoxDecoration(
          color: const Color(0xFFF2F2F7),
          borderRadius: BorderRadius.circular(6),
          border: Border.all(color: const Color(0xFFE1E1E1)),
        ),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(
              source,
              style: const TextStyle(
                fontSize: 11,
                fontWeight: FontWeight.w600,
                color: Color(0xFF333333),
              ),
            ),
            if (canLaunch) ...[
              const SizedBox(width: 3),
              const Icon(
                Icons.open_in_new,
                size: 11,
                color: Color(0xFF666666),
              ),
            ],
          ],
        ),
      ),
    );
  }

  /// 折叠头里常显的取件码大字；空码用提示语代替
  Widget _buildPickCodeText(ExpressEntry entry) {
    final code = entry.code.trim();
    if (code.isEmpty) {
      return const Text(
        '未填写取件码',
        style: TextStyle(
          fontSize: 14,
          color: Color(0xFFC7C7CC),
        ),
      );
    }
    return Text(
      code,
      maxLines: 1,
      overflow: TextOverflow.ellipsis,
      style: const TextStyle(
        fontSize: 26,
        height: 1.15,
        fontWeight: FontWeight.bold,
        letterSpacing: 2,
        color: Color(0xFF333333),
      ),
    );
  }

  /// 折叠副标题：名称 | 驿站
  String _captionOf(ExpressEntry entry) {
    final name = entry.name.trim();
    final station = entry.station.trim();
    if (name.isEmpty) return entry.displayTitle;
    if (station.isEmpty) return name;
    return '$name | $station';
  }

  /// 展开详情区：驿站/尾号/备注 + 复制取件码/复制全部/编辑
  Widget _buildDetailSection(ExpressEntry entry) {
    final hasDetail = entry.station.trim().isNotEmpty ||
        entry.phoneTail.trim().isNotEmpty ||
        entry.note.trim().isNotEmpty;
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
      decoration: const BoxDecoration(
        color: Color(0xFFFAFAFA),
        borderRadius: BorderRadius.only(
          bottomLeft: Radius.circular(12),
          bottomRight: Radius.circular(12),
        ),
        border: Border(
          top: BorderSide(
            color: Color(0xFFE1E1E1),
            width: 1,
          ),
        ),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(height: hasDetail ? 12 : 2),
          if (entry.station.trim().isNotEmpty) ...[
            const SizedBox(height: 12),
            _buildDetailRow('驿站', entry.station.trim(), Icons.storefront_outlined),
          ],
          if (entry.phoneTail.trim().isNotEmpty) ...[
            const SizedBox(height: 12),
            _buildDetailRow(
              '手机尾号',
              '尾号 ${entry.phoneTail.trim()}',
              Icons.phone_iphone,
            ),
          ],
          if (entry.note.trim().isNotEmpty) ...[
            const SizedBox(height: 12),
            _buildDetailRow('备注', entry.note.trim(), Icons.notes_outlined),
          ],
          SizedBox(height: hasDetail ? 16 : 4),
          Wrap(
            alignment: WrapAlignment.end,
            spacing: 8,
            runSpacing: 8,
            children: [
              TextButton.icon(
                onPressed: () => _copyFullInfo(entry),
                icon: const Icon(
                  Icons.copy_rounded,
                  size: 16,
                  color: Color(0xFF333333),
                ),
                label: const Text(
                  '复制全部',
                  style: TextStyle(
                    color: Color(0xFF333333),
                    fontWeight: FontWeight.w600,
                    fontSize: 13,
                  ),
                ),
                style: TextButton.styleFrom(
                  backgroundColor: Colors.white,
                  side: const BorderSide(color: Color(0xFFE1E1E1)),
                  padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 10),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(8),
                  ),
                ),
              ),
              TextButton.icon(
                onPressed: () => _copyCode(entry),
                icon: const Icon(Icons.copy_all_outlined, size: 18, color: Colors.white),
                label: const Text(
                  '复制取件码',
                  style: TextStyle(
                    color: Colors.white,
                    fontWeight: FontWeight.w600,
                  ),
                ),
                style: TextButton.styleFrom(
                  backgroundColor: const Color(0xFF333333),
                  padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(8),
                  ),
                ),
              ),
              TextButton.icon(
                onPressed: () => _openEdit(entry),
                icon: const Icon(Icons.edit_outlined, size: 18, color: Color(0xFF333333)),
                label: const Text(
                  '编辑',
                  style: TextStyle(
                    color: Color(0xFF333333),
                    fontWeight: FontWeight.w600,
                  ),
                ),
                style: TextButton.styleFrom(
                  backgroundColor: Colors.white,
                  side: const BorderSide(color: Color(0xFFE1E1E1)),
                  padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 10),
                  shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(8),
                  ),
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }

  /// 详情行：图标 + 标签 + 值
  Widget _buildDetailRow(String label, String value, IconData icon) {
    return Row(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Icon(icon, size: 18, color: const Color(0xFF999999)),
        const SizedBox(width: 12),
        Expanded(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                label,
                style: const TextStyle(
                  fontSize: 11,
                  fontWeight: FontWeight.w600,
                  color: Color(0xFF999999),
                  letterSpacing: 0.5,
                ),
              ),
              const SizedBox(height: 4),
              Text(
                value,
                style: const TextStyle(
                  fontSize: 15,
                  color: Color(0xFF333333),
                ),
              ),
            ],
          ),
        ),
      ],
    );
  }
}
