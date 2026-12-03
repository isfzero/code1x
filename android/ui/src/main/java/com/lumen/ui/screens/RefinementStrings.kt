package com.lumen.ui.screens

private fun LumenStrings.refined(en: String, ru: String, fa: String, zh: String) = when (localeCode) {
    "ru" -> ru; "fa" -> fa; "zh" -> zh; else -> en
}
val LumenStrings.community get() = refined("Community", "Сообщество", "انجمن", "社区")
val LumenStrings.communitySummary get() = refined("GitHub · Support · Telegram", "GitHub · Поддержка · Telegram", "گیت‌هاب · حمایت · تلگرام", "GitHub · 支持 · Telegram")
val LumenStrings.settingsTileFull get() = refined("Full · 4 × 4", "Полная · 4 × 4", "کامل · ۴ × ۴", "完整 · 4 × 4")
val LumenStrings.serverLayout get() = refined("Server layout", "Вид серверов", "چیدمان سرورها", "服务器布局")
val LumenStrings.serverLayoutList get() = refined("List", "Список", "فهرست", "列表")
val LumenStrings.serverLayoutGrid get() = refined("Compact grid", "Компактная сетка", "شبکهٔ فشرده", "紧凑网格")
val LumenStrings.cryptoSupport get() = refined("Cryptocurrency", "Криптовалюта", "رمزارز", "加密货币")
val LumenStrings.walletAddress get() = refined("Wallet address", "Адрес кошелька", "آدرس کیف پول", "钱包地址")

/** One line above the protocol list: tapping a name opens that section. */
val LumenStrings.protocolHint get() = refined("Tap a name to open its section", "Нажмите на название, чтобы открыть раздел", "روی اسم بزن تا بخش آن باز شود", "点击名称即可打开该分组")

/** Last protocol-menu entry: manual configs and configs of user-added subscriptions. */
val LumenStrings.personalConfigs get() = refined("Personal configs", "Личные конфиги", "کانفیگ‌های شخصی", "个人配置")
/** Profile inside the personal section that holds the configs added one by one. */
val LumenStrings.singleConfigs get() = refined("Single configs", "Одиночные конфиги", "کانفیگ‌های تکی", "单独配置")

/** Add sheet: the subscription tile and its name/URL form. */
val LumenStrings.addSubscriptionTile get() = refined("Subscription", "Подписка", "ساب‌لینک", "订阅")
val LumenStrings.subscriptionDialogTitle get() = refined("Add subscription", "Добавить подписку", "افزودن ساب‌لینک", "添加订阅")
val LumenStrings.subscriptionNameLabel get() = refined("Name", "Название", "نام", "名称")
val LumenStrings.subscriptionUrlLabel get() = refined("Subscription URL", "Ссылка подписки", "لینک ساب‌لینک", "订阅链接")
val LumenStrings.subscriptionUrlInvalid get() = refined("Enter a valid http or https link", "Введите корректную ссылку http или https", "یک لینک معتبر http یا https وارد کن", "请输入有效的 http 或 https 链接")
val LumenStrings.subscriptionConfirm get() = refined("Add", "Добавить", "افزودن", "添加")
val LumenStrings.subscriptionCancel get() = refined("Cancel", "Отмена", "انصراف", "取消")
