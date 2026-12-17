import 'dart:math';

/// 快递记录：取件码、驿站、地址等信息
class ExpressEntry {
  String id;

  /// 快递名称/物品名称，例如「顺丰」或「京东-耳机」
  String name;

  /// 取件码
  String code;

  /// 驿站/取件点名称
  String station;

  /// 快递来源平台（如 淘宝、京东、菜鸟）
  String source;

  /// 收货地址
  String address;

  /// 收件手机号后四位
  String phoneTail;

  /// 备注
  String note;

  /// 是否已取件
  bool isPicked;

  DateTime createdAt;
  DateTime updatedAt;

  ExpressEntry({
    String? id,
    this.name = '',
    this.code = '',
    this.station = '',
    this.source = '',
    this.address = '',
    this.phoneTail = '',
    this.note = '',
    this.isPicked = false,
    DateTime? createdAt,
    DateTime? updatedAt,
  }) : id = id ?? DateTime.now().microsecondsSinceEpoch.toString() + Random().nextInt(1000).toString(),
       createdAt = createdAt ?? DateTime.now(),
       updatedAt = updatedAt ?? DateTime.now();

  /// 列表上显示的标题：名称优先，其次驿站
  String get displayTitle {
    if (name.trim().isNotEmpty) return name.trim();
    if (station.trim().isNotEmpty) return station.trim();
    return '未命名快递';
  }

  Map<String, dynamic> toJson() {
    return {
      'id': id,
      'name': name,
      'code': code,
      'station': station,
      'source': source,
      'address': address,
      'phoneTail': phoneTail,
      'note': note,
      'isPicked': isPicked,
      'createdAt': createdAt.toIso8601String(),
      'updatedAt': updatedAt.toIso8601String(),
    };
  }

  factory ExpressEntry.fromJson(Map<String, dynamic> json) {
    return ExpressEntry(
      id: json['id']?.toString(),
      name: json['name'] ?? '',
      code: json['code'] ?? '',
      station: json['station'] ?? '',
      source: json['source'] ?? '',
      address: json['address'] ?? '',
      phoneTail: json['phoneTail'] ?? '',
      note: json['note'] ?? '',
      isPicked: json['isPicked'] ?? false,
      createdAt: json['createdAt'] != null ? DateTime.tryParse(json['createdAt']) : null,
      updatedAt: json['updatedAt'] != null ? DateTime.tryParse(json['updatedAt']) : null,
    );
  }

  ExpressEntry copyWith({
    String? name,
    String? code,
    String? station,
    String? source,
    String? address,
    String? phoneTail,
    String? note,
    bool? isPicked,
  }) {
    return ExpressEntry(
      id: id,
      name: name ?? this.name,
      code: code ?? this.code,
      station: station ?? this.station,
      source: source ?? this.source,
      address: address ?? this.address,
      phoneTail: phoneTail ?? this.phoneTail,
      note: note ?? this.note,
      isPicked: isPicked ?? this.isPicked,
      createdAt: createdAt,
      updatedAt: DateTime.now(),
    );
  }
}

/// 快递来源平台配置：用于识别来源与一键跳转目标 App
class ExpressPlatform {
  final String id;

  /// 平台显示名称，如「淘宝」「京东」
  final String name;

  /// Android 包名，如 com.taobao.taobao
  final String packageName;

  /// 内部页面 DeepLink（优先尝试，失败自动降级到主界面）
  final String deepLink;

  /// 自动识别关键词
  final List<String> keywords;

  /// 是否启用
  final bool enabled;

  /// 是否内置默认平台
  final bool isBuiltin;

  const ExpressPlatform({
    required this.id,
    required this.name,
    required this.packageName,
    this.deepLink = '',
    this.keywords = const [],
    this.enabled = true,
    this.isBuiltin = false,
  });

  Map<String, dynamic> toJson() {
    return {
      'id': id,
      'name': name,
      'packageName': packageName,
      'deepLink': deepLink,
      'keywords': keywords,
      'enabled': enabled,
      'isBuiltin': isBuiltin,
    };
  }

  factory ExpressPlatform.fromJson(Map<String, dynamic> json) {
    return ExpressPlatform(
      id: json['id']?.toString() ?? '',
      name: json['name'] ?? '',
      packageName: json['packageName'] ?? '',
      deepLink: json['deepLink'] ?? '',
      keywords: (json['keywords'] as List<dynamic>?)
              ?.map((e) => e.toString())
              .where((e) => e.trim().isNotEmpty)
              .toList() ??
          const [],
      enabled: json['enabled'] ?? true,
      isBuiltin: json['isBuiltin'] ?? false,
    );
  }

  ExpressPlatform copyWith({
    String? name,
    String? packageName,
    String? deepLink,
    List<String>? keywords,
    bool? enabled,
  }) {
    return ExpressPlatform(
      id: id,
      name: name ?? this.name,
      packageName: packageName ?? this.packageName,
      deepLink: deepLink ?? this.deepLink,
      keywords: keywords ?? this.keywords,
      enabled: enabled ?? this.enabled,
      isBuiltin: isBuiltin,
    );
  }

  /// 内置常见电商平台默认配置（支持用户在配置页修改或补充）
  static List<ExpressPlatform> defaults() {
    return const [
      ExpressPlatform(
        id: 'builtin_taobao',
        name: '淘宝',
        packageName: 'com.taobao.taobao',
        deepLink: 'taobao://',
        keywords: ['淘宝', '天猫', '菜鸟'],
        isBuiltin: true,
      ),
      ExpressPlatform(
        id: 'builtin_jd',
        name: '京东',
        packageName: 'com.jingdong.app.mall',
        deepLink: 'openapp.jdmobile://virtual?params={"category":"jump","des":"HomePage"}',
        keywords: ['京东', '京喜'],
        isBuiltin: true,
      ),
      ExpressPlatform(
        id: 'builtin_pdd',
        name: '拼多多',
        packageName: 'com.xunmeng.pinduoduo',
        deepLink: 'pinduoduo://com.xunmeng.pinduoduo/',
        keywords: ['拼多多', '多多买菜'],
        isBuiltin: true,
      ),
      ExpressPlatform(
        id: 'builtin_cainiao',
        name: '菜鸟',
        packageName: 'com.cainiao.wireless',
        deepLink: 'cainiao://',
        keywords: ['菜鸟裹裹', '菜鸟'],
        isBuiltin: true,
      ),
      ExpressPlatform(
        id: 'builtin_douyin',
        name: '抖音',
        packageName: 'com.ss.android.ugc.aweme',
        deepLink: 'snssdk1128://',
        keywords: ['抖音', '抖店'],
        isBuiltin: true,
      ),
      ExpressPlatform(
        id: 'builtin_dewu',
        name: '得物',
        packageName: 'com.shizhuang.duapp',
        deepLink: 'duapp://',
        keywords: ['得物'],
        isBuiltin: true,
      ),
      ExpressPlatform(
        id: 'builtin_xhs',
        name: '小红书',
        packageName: 'com.xingin.xhs',
        deepLink: 'xhsdiscover://',
        keywords: ['小红书'],
        isBuiltin: true,
      ),
    ];
  }
}
