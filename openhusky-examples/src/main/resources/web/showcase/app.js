(() => {
    "use strict";

    const LANG_STORAGE_KEY = "openhusky-showcase-lang-v1";
    const LLM_STORAGE_KEY = "openhusky-showcase-llm-v1";

    const PROVIDER_DEFAULTS = {
        "deepseek": {
            baseUrl: "https://api.deepseek.com",
            model: "deepseek-chat"
        },
        "openai": {
            baseUrl: "https://api.openai.com",
            model: "gpt-4o-mini"
        },
        "openai-responses": {
            baseUrl: "https://api.openai.com",
            model: "gpt-4.1-mini"
        },
        "anthropic": {
            baseUrl: "https://api.anthropic.com",
            model: "claude-sonnet-4-20250514"
        },
        "gemini": {
            baseUrl: "https://generativelanguage.googleapis.com",
            model: "gemini-2.5-flash"
        },
        "openai-compat": {
            baseUrl: "https://openrouter.ai/api/v1",
            model: "openai/gpt-4o-mini"
        }
    };

    const SHOP_ZH_META = {
        "HG-RUN-PACE": {
            title: "Strider Pace Pro 竞速跑鞋",
            desc: "轻量化氮气超临界中底日常训练鞋，兼顾节奏跑与 10K 速度训练。",
            specs: "224g · 8mm 坡差 · PEBAX 中底",
            badge: "超值首选",
            brandLine: "HuskyGear 跑步实验室",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天路跑试穿 · 1 年质保",
            highlights: [
                "超临界氮气注入 PEBAX 中底，能量回弹高达 84%",
                "工程单丝网布鞋面精准锁定足弓，长距离不闷热",
                "高耐磨碳素橡胶大底，支持 450+ 英里公路训练",
                "灵敏前掌滚动弧度，轻松从慢跑切换至高配速节奏跑"
            ],
            specTable: {
                "单只重量": "224 g (US 9)",
                "前后坡差": "8 mm (35 / 27 mm)",
                "中底材质": "氮气超临界 PEBAX",
                "适用路面": "公路 / 塑胶跑道",
                "鞋面工艺": "透气单丝工程网布"
            }
        },
        "HG-RUN-CLOUD": {
            title: "CloudStride Max 缓震跑鞋",
            desc: "双密度厚底马拉松缓震跑鞋，长距离慢跑轻松省力。",
            specs: "258g · 6mm 坡差 · 双层缓震泡棉",
            badge: "口碑之选",
            brandLine: "HuskyGear 跑步实验室",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天路跑试穿 · 1 年质保",
            highlights: [
                "41mm 双密度滚动厚底，高效吸收水泥路面连续冲击",
                "加厚针织鞋领贴合跟腱，长距离备赛减少磨脚",
                "加宽稳定着地平台，兼顾正常足弓与轻度内旋跑者",
                "专为大跑量恢复跑与半马/全马长距离拉练打造"
            ],
            specTable: {
                "单只重量": "258 g (US 9)",
                "前后坡差": "6 mm (41 / 35 mm)",
                "中底材质": "双密度 AeroCloud 泡棉",
                "适用场景": "公路 / 马拉松长距离",
                "鞋面工艺": "自适应 3D 针织"
            }
        },
        "HG-RUN-TRAIL": {
            title: "TerraGrip Trail X 越野跑鞋",
            desc: "4.5mm Vibram 大底齿耳搭配防刺护板，从容应对湿滑技术地形。",
            specs: "272g · 4.5mm 深齿 · 防撕裂鞋面",
            badge: "全地形",
            brandLine: "HuskyGear 越野分部",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天越野试穿 · 1 年质保",
            highlights: [
                "4.5mm 多向深齿耳强劲咬合泥地、湿树根与高山花岗岩",
                "防弹防撕裂网布快速排水，抵御碎石坡刮擦磨损",
                "分段式 TPU 防刺护板保护前掌跖骨且不失路感",
                "强化防撞鞋头与鞋带收纳袋，技术下坡更安心"
            ],
            specTable: {
                "单只重量": "272 g (US 9)",
                "齿耳深度": "4.5 mm 湿滑止滑配方",
                "防护结构": "前掌 TPU 防刺护板",
                "适用路面": "技术越野 / 泥泞山径",
                "鞋面工艺": "DWR 防泼水防撕裂网布"
            }
        },
        "HG-RUN-AERO": {
            title: "AeroCarbon 碳板竞速鞋",
            desc: "全掌勺型碳纤维板搭配超临界竞速发泡，专为比赛日打造。",
            specs: "196g · 全掌碳板 · 8mm 坡差",
            badge: "竞速比赛日",
            brandLine: "HuskyGear 精英竞速实验室",
            shippingEta: "优先特快专递 · 仅余少量库存",
            warranty: "30 天试穿 · 正品保障",
            highlights: [
                "全掌翼型碳纤维推进板，高速步频下释放澎湃推进力",
                "196g 羽量级赛鞋结构，搭配半透明 VaporWeave 鞋面",
                "合规 39.5mm 后跟栈高与超临界 PEBA 竞速回弹泡棉",
                "锯齿竞速鞋带在补给站泼水后依然牢牢锁紧"
            ],
            specTable: {
                "单只重量": "196 g (US 9)",
                "前后坡差": "8 mm (39.5 / 31.5 mm)",
                "推进结构": "全掌翼型碳纤维板",
                "适用赛事": "全马 / 半马比赛日",
                "鞋面工艺": "半透明 VaporWeave"
            }
        },
        "HG-AUD-PULSE": {
            title: "HuskyAudio Pulse 降噪耳机",
            desc: "混合 -45dB 自适应主动降噪头戴耳机，48 小时超长续航。",
            specs: "48h 续航 · 蓝牙 5.4 双设备 · USB-C 无损",
            badge: "编辑精选",
            brandLine: "HuskyAudio 声学实验室",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天试听 · 2 年官方质保",
            highlights: [
                "8 麦克风混合自适应降噪，最高削减 -45dB 机舱与办公噪音",
                "开启降噪 48 小时续航，USB-C 快充 10 分钟即可播放 6 小时",
                "蓝牙 5.4 无缝双设备切换 + 24-bit/96kHz USB-C 有线无损模式",
                "40mm 铍振膜动圈单元搭配冰感记忆海绵耳罩"
            ],
            specTable: {
                "主动降噪": "混合自适应 -45 dB",
                "续航表现": "48h 降噪开 / 65h 降噪关",
                "连接方式": "蓝牙 5.4 双设备 · USB-C DAC · 3.5mm",
                "发声单元": "40 mm 铍镀层动圈",
                "机身重量": "254 g"
            }
        },
        "HG-AUD-STUDIO": {
            title: "AcousticPro Studio 真无线耳机",
            desc: "IPX5 运动防汗真无线耳机，支持空间音频与 6 麦高清通话。",
            specs: "32h 续航盒 · IPX5 防汗 · 6 麦波束成形",
            badge: "便携降噪",
            brandLine: "HuskyAudio 声学实验室",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天试听 · 2 年官方质保",
            highlights: [
                "单耳仅 4.9g 人体工学腔体，间歇冲刺与通勤稳固贴合",
                "6 麦 AI 抗风噪波束成形，户外大风通话依然清晰",
                "总续航 32 小时，支持 Qi 无线充电与 USB-C 闪充",
                "IPX5 抗汗防水与 8 段自定义均衡器调音"
            ],
            specTable: {
                "续航表现": "单次 8h / 充电盒 32h",
                "防水等级": "IPX5 防汗防泼溅",
                "麦克风": "6 麦 AI 波束成形",
                "音频编码": "AAC · LDAC · LC3",
                "充电方式": "USB-C + Qi 无线充"
            }
        },
        "HG-AUD-OPEN": {
            title: "AeroBone OpenRun 骨传导耳机",
            desc: "轻羽级钛合金开放式骨传导耳机，路跑安全听清环境音。",
            specs: "26g · IP67 防水 · 10h 续航",
            badge: "开放聆听",
            brandLine: "HuskyAudio 运动系列",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天试用 · 2 年防汗质保",
            highlights: [
                "开放式声学传振保持双耳通透，骑行与城市路跑更安全",
                "全包裹记忆钛合金骨架仅 26g，可与运动太阳镜舒适共存",
                "IP67 级防水密封，暴雨与跑后水洗皆无压力",
                "10 小时持久续航，磁吸快充 5 分钟满足 90 分钟跑步"
            ],
            specTable: {
                "机身重量": "26 g 钛合金骨架",
                "防护等级": "IP67 浸水级防水",
                "续航表现": "10 小时连续播放",
                "蓝牙版本": "蓝牙 5.3 双设备连接",
                "快充规格": "5 分钟充电 = 1.5 小时"
            }
        },
        "HG-DSK-KEY80": {
            title: "KeyForge 75 客制化机械键盘",
            desc: "Gasket 结构 CNC 铝合金 75% 配列机械键盘，支持热插拔轴体。",
            specs: "QMK/VIA · 三模无线 · PBT 键帽",
            badge: "极客最爱",
            brandLine: "HuskyDesk 桌面工作室",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天桌面试用 · 2 年质保",
            highlights: [
                "1.65kg CNC 精雕 6063 铝合金机身，内置三层 PORON 消音棉",
                "三模连接：2.4GHz 1000Hz 接收器、3 设备蓝牙 5.3 与 USB-C 有线",
                "开源 QMK / VIA 改键支持 + 滚花铝合金音量宏旋钮",
                "双色注塑原厂高度 PBT 键帽，长期编程不打油"
            ],
            specTable: {
                "键盘配列": "75% (82 键 + 金属旋钮)",
                "机身材质": "CNC 6063 阳极氧化铝",
                "内胆结构": "硅胶 Gasket + PORON",
                "固件生态": "QMK / VIA 开源可编程",
                "电池容量": "4000 mAh (关灯约 220h)"
            }
        },
        "HG-DSK-DOCK": {
            title: "ThunderHub 12 合 1 雷电扩展坞",
            desc: "单线 96W PD 供电雷电 4 扩展坞，支持双 4K60 输出与 2.5G 网口。",
            specs: "96W PD · 双路 4K60 · SD 4.0 · 2.5GbE",
            badge: "专业桌面",
            brandLine: "HuskyDesk 桌面工作室",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天桌面试用 · 3 年专业质保",
            highlights: [
                "认证 40Gbps 雷电 4 上行接口，单线提供稳定 96W 主机快充",
                "轻松驱动双路 4K@60Hz 显示器或单路 6K/8K 专业屏幕",
                "前置 UHS-II SD 4.0 读卡槽 (312 MB/s) + 20W USB-C 手机快充",
                "无风扇铝合金散热机身，高负载下依然静音运行"
            ],
            specTable: {
                "上行接口": "雷电 4 (40 Gbps · 96W PD)",
                "视频输出": "双路 4K60 或单路 8K30",
                "有线网络": "2.5 Gbps RJ45 以太网",
                "读卡器": "SD 4.0 UHS-II (312 MB/s)",
                "扩展端口": "3× TB4 · 4× USB-A · 音频"
            }
        },
        "HG-DSK-LAMP": {
            title: "HaloBar Pro 屏幕挂灯",
            desc: "非对称光学防眩光屏幕挂灯，配备无线旋钮调光器。",
            specs: "CRI 97+ · 2700K-6500K · 零屏幕反光",
            badge: "防眩护眼",
            brandLine: "HuskyDesk 桌面工作室",
            shippingEta: "免费 2 日达 · 今日发货",
            warranty: "30 天试用 · 2 年质保",
            highlights: [
                "45° 非对称光学透镜照亮键盘桌面，屏幕零反光零眩光",
                "演播室级 Ra≥97 高显色全光谱 LED，减轻夜间用眼疲劳",
                "配重 CNC 无线金属旋钮，丝滑调节亮度与 2700K–6500K 色温",
                "重力枢轴夹具稳固适配超薄与曲面显示器，无需胶贴"
            ],
            specTable: {
                "显色指数": "Ra ≥ 97 高显色",
                "色温范围": "2700K – 6500K 无级调节",
                "控制器": "2.4GHz 无线 CNC 旋钮",
                "中心照度": "950 Lux 桌面均匀照亮",
                "供电方式": "USB-C 5V/1.5A"
            }
        }
    };

    const TENANT_ZH_META = {
        "nimbus-cloud": {
            displayName: "NimbusCloud 企业云服务",
            industry: "云基础设施与 API 平台",
            quickPrompts: [
                "我们的 INV-9042 ($240) 账单遭遇了 3 小时故障中断 — 请申请 SLA 赔付，并备注我是企业级（Enterprise）客户",
                "查询我账户下已保存的档案信息和偏好",
                "请帮我把 EU-West 区域延迟飙升问题升级到工程团队"
            ]
        },
        "trail-peak": {
            displayName: "TrailPeak 户外装备零售",
            industry: "专业高山与越野户外装备",
            quickPrompts: [
                "我买的 $185 Alpine 冲锋衣主拉链坏了 — 我想申请退款，并偏好通过邮件接收通知",
                "我的订单后续会通过什么方式通知我？",
                "帮我查一下订单 ORD-TP-7721 的状态"
            ]
        }
    };

    const I18N = {
        en: {
            pageTitle: "OpenHusky Showcase — Shop Copilot & Enterprise Support Desk",
            brandTitle: "OpenHusky Showcase",
            brandSub: "Java 21 Agent Runtime · AG-UI SSE · Skills · OTel",
            navShop: "E-Commerce Copilot",
            navSupport: "Enterprise Support Desk",
            navShopShort: "E-Commerce",
            navSupportShort: "Support Desk",
            mobileTabStorefront: "Storefront",
            mobileTabCopilot: "Copilot",
            mobileTabChat: "Conversation",
            mobileTabOps: "CRM & Ops",
            mobileTabKb: "Inbox & SOPs",
            btnAskCopilot: "Ask",
            btnDetails: "Details",
            btnCartShort: "+ Cart",
            shopAskProductPrompt: (title, sku) => `Tell me about ${title} (${sku}) — is it a good pick?`,
            jumpToCopilotApproval: "Approval required in Copilot",
            jumpToCopilotCart: "Order placed! Continue shopping or open Copilot.",
            btnOpenCopilot: "Copilot →",
            btnReviewInOps: "Review in Ops →",
            offlineDemo: "Offline Demo",
            livePrefix: "Live",
            shopStorefrontTitle: "HuskyGear Flagship Store",
            shopStorefrontMeta: "Performance Running · Studio Audio · Precision Desk",
            heroKicker: "SPRING PERFORMANCE COLLECTION",
            heroTitle: "Engineered for Speed, Focus & Flow",
            heroSub: "Compare specs side-by-side or ask our Rufus-style AI Copilot for tailored gear picks.",
            heroCtaTopPicks: "Explore Top Picks",
            heroCtaAskStylist: "✨ Ask AI Stylist",
            heroStylistPrompt: "What are your top rated picks across running and audio right now?",
            trustShipping: "🚚 Free 2-Day Express",
            trustTrial: "🔄 30-Day Wear Trial",
            trustWarranty: "🛡️ 2-Year Warranty",
            catAll: "All",
            catRunning: "Running",
            catAudio: "Audio",
            catDeskTech: "Desk Tech",
            shopSearchPlaceholder: "Search gear, SKUs, specs...",
            btnCompare: "Compare",
            btnOrders: "Orders",
            btnCart: "Cart",
            cartDrawerTitle: "Shopping Bag · Synced Live",
            btnClear: "Clear",
            btnManualCheckout: "Express Checkout",
            ordersDrawerTitle: "Confirmed Orders",
            btnClose: "Close",
            comparePanelTitle: "Product Comparison Matrix",
            shopCopilotTitle: "HuskyGear AI Copilot",
            shopCopilotSub: "Grounded Reviews · Live Inventory · Express Checkout",
            btnResetChat: "New Chat",
            shopChips: [
                "Best running shoes under $250",
                "Add the best value pick to cart & place order",
                "Compare top 2 audio picks"
            ],
            steerStatusLabel: "Copilot searching — refine mid-run:",
            btnQuickSteer: 'Steer: "Actually under $200"',
            quickSteerPrompt: "Actually under $200",
            btnStop: "Stop",
            shopInputPlaceholder: "Ask HuskyGear Copilot (e.g. Best running shoes under $250)...",
            btnSend: "Send",
            copilotPick: "✨ Copilot Pick",
            copilotPickPrefix: "Copilot Pick: ",
            savePrefix: "Save $",
            inStockShipsToday: "In Stock · Ships Today",
            onlyLeftInStock: (n) => `Only ${n} left`,
            compareCheckLabel: "Compare",
            compareAddedLabel: "Comparing ✓",
            btnAddToCart: "+ Add to Cart",
            pdpAddedFeedback: "✓ Added to Cart",
            cartEmpty: "Your shopping bag is empty.",
            qtyLabel: "Qty",
            btnRemove: "Remove",
            subtotalLabel: "Subtotal",
            shippingLabel: "2-Day Express Shipping",
            freeShippingVal: "FREE",
            estimatedTotalLabel: "Estimated Total",
            ordersEmpty: "No orders placed yet.",
            orderPlacedStep: "✓ Order Placed",
            preparingDispatchStep: "● Preparing Dispatch",
            expressDeliveryStep: "○ 2-Day Express",
            shipToLabel: "Ship to:",
            runningCompare: "Running typed ProductComparison...",
            thSku: "SKU",
            thProduct: "Product",
            thPrice: "Price",
            thRating: "Rating",
            thStrength: "Key Strength",
            thTradeoff: "Tradeoff",
            winnerLabel: "Winner",
            steeredNotePrefix: "Steered mid-run: ",
            approvalRequired: "Approval Required:",
            btnApprove: "Approve",
            btnReject: "Reject",
            statusApproved: "Approved",
            statusRejected: "Rejected",
            errorPrefix: "Error: ",
            rufusLabel: "Recommended Gear (Click for Details or + Cart)",
            toolsActiveLabel: (n) => `Checking ${n} live data source${n > 1 ? "s" : ""}...`,
            toolsDoneLabel: (n) => `Verified via ${n} live tool call${n > 1 ? "s" : ""}`,
            pdpColorLabel: "Colorway",
            pdpSizeLabel: "Size / Edition",
            pdpAddToCart: "Add to Cart",
            pdpAskCopilot: "✨ Ask Copilot about this item",
            pdpHighlightsTitle: "Key Highlights",
            pdpSpecsTitle: "Technical Specifications",
            pdpReviewsTitle: "Verified Buyer Reviews",
            pdpRelatedTitle: "Frequently Viewed Together",
            pdpVerifiedPurchase: "Verified Purchase",
            pdpLoadingReviews: "Loading verified buyer reviews...",
            pdpReviewsCount: (r, c) => `${r.toFixed(1)} · ${c} verified reviews`,
            labelBrandTenant: "Workspace:",
            labelCustomer: "Customer:",
            btnNewSession: "+ New Session",
            threadPrefix: "thread: ",
            btnProbe403: "Test Cross-Tenant Access (403)",
            badgeTenantIsolated: "🔒 Tenant Isolated",
            tabInbox: "Inbox",
            tabPolicySops: "Policy SOPs",
            inboxQueueLabel: "Active Ticket Queue",
            slaLiveTag: "SLA Live",
            supportKbTitle: "Skills & Policy SOPs",
            deskSuffix: " Desk",
            statusAwaitingSupervisor: "Awaiting Supervisor",
            supportInputPlaceholder: "Reply or test customer inquiry...",
            tabCustomer: "Customer",
            tabTriage: "Triage",
            tabApprovals: "Approvals",
            tabMemory: "Memory",
            tabTraces: "OTel",
            customerCrmSub: "Customer 360 & Live Order / Invoice State",
            crmCompanyLabel: "Organization",
            crmRoleLabel: "Role",
            crmLocationLabel: "Location",
            crmLtvLabel: "Account Value",
            crmSlaLabel: "SLA Target",
            crmMemberSinceLabel: "Member Since",
            crmActiveOrdersTitle: "Linked Orders & Invoices (Live State)",
            crmNoOrders: "No orders or invoices on file for this customer.",
            btnSimulateInquiry: "▶ Simulate Inquiry",
            aiAgentBadge: "AI Agent · Verified Policy",
            triageSub: "Structured Output via <code>TicketTriage</code>",
            btnRunTriage: "Run Triage",
            approvalsSub: "Supervisor HITL Queue (Tenant-Scoped)",
            btnRefresh: "Refresh",
            memorySub: "<code>CustomerMemorySidecar</code> (Persists Across New Session)",
            tracesSub: "<code>openhusky-otel</code> Waterfall (<code>openhusky.tenant.id</code>)",
            skillPrefix: "Skill: ",
            probing403: "Probing cross-tenant session isolation...",
            probeResultTitle: "Security Probe Result: HTTP ",
            probeTriedAccess: "Caller",
            probeTriedThread: "tried to access",
            probeThreadWord: "thread",
            btnDismiss: "Dismiss",
            runningTriage: "Running structured TicketTriage...",
            metricCategory: "Category",
            metricSeverity: "Severity",
            metricSentiment: "Sentiment",
            metricConfidence: "Confidence",
            metricSupervisor: "Supervisor Required",
            supervisorYes: "Yes (HITL Guarded)",
            supervisorNo: "No",
            metricCitedPolicies: "Cited Policies",
            metricRecAction: "Recommended Action",
            noPendingApprovals: "No pending HITL approvals for ",
            supervisorApprovalTitle: "Supervisor Approval:",
            approvalTargetLabel: "Reference",
            approvalAmountLabel: "Amount",
            approvalReasonLabel: "Reason",
            sessionLabel: "Session:",
            userLabel: "User:",
            executedActionsTitle: "Executed Actions Audit Log",
            noMemorySaved: "No customer memory saved yet for ",
            noTracesRecorded: "No OTel spans recorded yet for ",
            traceWord: "Trace",
            spansWord: "spans",
            inOutFmt: (i, o) => `${i} in / ${o} out`,
            statusMap: {
                "PAID": "PAID",
                "CREDITED": "CREDITED",
                "DELIVERED": "DELIVERED",
                "REFUNDED": "REFUNDED",
                "OPEN": "OPEN",
                "WAITING": "WAITING",
                "RESOLVED": "RESOLVED",
                "AWAITING SUPERVISOR": "AWAITING SUPERVISOR"
            },
            modalTitle: "Model & API Key Settings",
            modalSubtitle: "Switch between scripted offline demo and your own live LLM (BYOK)",
            modalModeLabel: "Execution Mode",
            modeMockBtn: "Offline Demo (Scripted)",
            modeLiveBtn: "Live LLM (BYOK)",
            byokMockInfo: "Running deterministic scripted agents with zero API key required. Switch to Live LLM (BYOK) above to test with your own model.",
            labelProvider: "Provider",
            labelModelId: "Model ID",
            labelBaseUrl: "Base URL",
            labelApiKey: "API Key",
            privacyNote: "🔒 Stored only in your browser localStorage; never saved on the server.",
            btnTestConn: "Test Connection",
            btnResetOffline: "Reset to Offline Demo",
            btnCancel: "Cancel",
            btnSaveApply: "Save & Apply",
            testingConn: "Testing connection...",
            testConnOk: (p, m, ms) => `✓ Connected · ${p}/${m} (${ms}ms)`,
            testConnErr: (msg) => `✕ ${msg}`,
            errApiKeyRequired: "Please enter an API Key for Live LLM mode.",
            errBaseUrlRequired: "Please enter a valid http(s) Base URL for OpenAI-Compatible mode.",
            providerNames: {
                "deepseek": "DeepSeek",
                "openai": "OpenAI (Chat Completions)",
                "openai-responses": "OpenAI Responses",
                "anthropic": "Anthropic Claude",
                "gemini": "Google Gemini",
                "openai-compat": "OpenAI-Compatible (Custom Base URL)"
            }
        },
        zh: {
            pageTitle: "OpenHusky 交互式演示 — 智能导购 & 企业级多租户客服台",
            brandTitle: "OpenHusky 交互式演示",
            brandSub: "Java 21 智能体运行时 · AG-UI SSE · 技能披露 · OTel 链路追踪",
            navShop: "电商智能导购",
            navSupport: "企业级多租户客服台",
            navShopShort: "电商导购",
            navSupportShort: "客服工作台",
            mobileTabStorefront: "商店",
            mobileTabCopilot: "导购助手",
            mobileTabChat: "对话",
            mobileTabOps: "CRM 与运维",
            mobileTabKb: "收件箱与 SOP",
            btnAskCopilot: "问导购",
            btnDetails: "详情",
            btnCartShort: "+ 加购",
            shopAskProductPrompt: (title, sku) => `介绍一下 ${title} (${sku})，适合什么需求？`,
            jumpToCopilotApproval: "结算需要您在导购助手中审批",
            jumpToCopilotCart: "订单已提交！可继续浏览或查看导购助手。",
            btnOpenCopilot: "前往导购 →",
            btnReviewInOps: "前往运维审批 →",
            offlineDemo: "离线演示模式",
            livePrefix: "在线",
            shopStorefrontTitle: "HuskyGear 官方旗舰店",
            shopStorefrontMeta: "专业跑步装备 · 声学耳机 · 桌面外设",
            heroKicker: "春季旗舰性能系列",
            heroTitle: "为速度、专注与心流而生",
            heroSub: "支持实时规格对比，也可随时呼唤 Rufus 风格 AI 导购推荐最适合您的装备。",
            heroCtaTopPicks: "浏览高分精选",
            heroCtaAskStylist: "✨ 咨询 AI 选品顾问",
            heroStylistPrompt: "推荐目前评分最高的跑鞋和降噪耳机",
            trustShipping: "🚚 免费 2 日达特快",
            trustTrial: "🔄 30 天无忧试穿试用",
            trustWarranty: "🛡️ 2 年官方质保",
            catAll: "全部",
            catRunning: "跑步装备",
            catAudio: "影音耳机",
            catDeskTech: "桌面外设",
            shopSearchPlaceholder: "搜索商品名称、SKU 或参数...",
            btnCompare: "对比",
            btnOrders: "订单",
            btnCart: "购物车",
            cartDrawerTitle: "实时购物袋（AG-UI STATE_DELTA 同步）",
            btnClear: "清空",
            btnManualCheckout: "立即结算",
            ordersDrawerTitle: "已确认订单",
            btnClose: "关闭",
            comparePanelTitle: "结构化商品对比矩阵",
            shopCopilotTitle: "HuskyGear AI 智能导购",
            shopCopilotSub: "真实评价检索 · 实时库存 · HITL 人工审批下单",
            btnResetChat: "新建对话",
            shopChips: [
                "推荐 $250 以内最好的跑鞋",
                "把性价比最高的那双加入购物车并下单",
                "对比最热门的两款音频耳机"
            ],
            steerStatusLabel: "导购检索中 — 实时纠偏:",
            btnQuickSteer: '纠偏: "改成 $200 以内"',
            quickSteerPrompt: "改成 $200 以内",
            btnStop: "停止",
            shopInputPlaceholder: "向导购助手提问（如：推荐 $250 以内最好的跑鞋）...",
            btnSend: "发送",
            copilotPick: "✨ AI 精选",
            copilotPickPrefix: "导购推荐: ",
            savePrefix: "立省 $",
            inStockShipsToday: "现货 · 今日发货",
            onlyLeftInStock: (n) => `仅剩 ${n} 件`,
            compareCheckLabel: "对比",
            compareAddedLabel: "已选对比 ✓",
            btnAddToCart: "+ 加入购物车",
            pdpAddedFeedback: "✓ 已加入购物车",
            cartEmpty: "您的购物袋为空。",
            qtyLabel: "数量",
            btnRemove: "移除",
            subtotalLabel: "商品小计",
            shippingLabel: "2 日达特快运费",
            freeShippingVal: "免运费",
            estimatedTotalLabel: "应付总额",
            ordersEmpty: "暂无已下单记录。",
            orderPlacedStep: "✓ 订单已提交",
            preparingDispatchStep: "● 仓库配货中",
            expressDeliveryStep: "○ 2 日达特快配送",
            shipToLabel: "收货地址：",
            runningCompare: "正在生成结构化商品对比 (ProductComparison)...",
            thSku: "SKU",
            thProduct: "商品",
            thPrice: "价格",
            thRating: "评分",
            thStrength: "核心优势",
            thTradeoff: "取舍建议",
            winnerLabel: "推荐首选",
            steeredNotePrefix: "已触发运行中纠偏：",
            approvalRequired: "需要人工审批：",
            btnApprove: "批准执行",
            btnReject: "拒绝",
            statusApproved: "已批准",
            statusRejected: "已拒绝",
            errorPrefix: "错误：",
            rufusLabel: "AI 推荐商品（点击查看详情或直接加购）",
            toolsActiveLabel: (n) => `正在并行检索 ${n} 个实时数据源...`,
            toolsDoneLabel: (n) => `已完成 ${n} 项实时工具核验`,
            pdpColorLabel: "可选配色",
            pdpSizeLabel: "尺码 / 版本",
            pdpAddToCart: "加入购物车",
            pdpAskCopilot: "✨ 向 AI 导购咨询此商品",
            pdpHighlightsTitle: "核心亮点",
            pdpSpecsTitle: "详细规格参数",
            pdpReviewsTitle: "已购买家真实评价",
            pdpRelatedTitle: "常一起浏览的相关装备",
            pdpVerifiedPurchase: "已核验购买",
            pdpLoadingReviews: "正在加载已购用户评价...",
            pdpReviewsCount: (r, c) => `${r.toFixed(1)} · ${c} 条真实评价`,
            labelBrandTenant: "租户工作区:",
            labelCustomer: "当前客户:",
            btnNewSession: "+ 新建会话",
            threadPrefix: "会话: ",
            btnProbe403: "测试跨租户越权拦截 (403)",
            badgeTenantIsolated: "🔒 多租户隔离",
            tabInbox: "工单收件箱",
            tabPolicySops: "政策与 SOP",
            inboxQueueLabel: "待处理工单队列",
            slaLiveTag: "SLA 监控中",
            supportKbTitle: "技能与政策 SOP",
            deskSuffix: " 智能客服台",
            statusAwaitingSupervisor: "等待主管审批",
            supportInputPlaceholder: "输入客服回复或模拟客户咨询...",
            tabCustomer: "客户档案",
            tabTriage: "智能分诊",
            tabApprovals: "人工审批",
            tabMemory: "跨会话记忆",
            tabTraces: "OTel 链路",
            customerCrmSub: "Customer 360 档案 & 订单/账单实时状态",
            crmCompanyLabel: "所属组织",
            crmRoleLabel: "职位 / 身份",
            crmLocationLabel: "所在地区",
            crmLtvLabel: "客户价值 (LTV/ARR)",
            crmSlaLabel: "SLA 响应标准",
            crmMemberSinceLabel: "注册时间",
            crmActiveOrdersTitle: "关联订单与账单（实时状态）",
            crmNoOrders: "当前客户暂无关联订单或账单。",
            btnSimulateInquiry: "▶ 发送客户咨询",
            aiAgentBadge: "AI 客服 · 已核验政策",
            triageSub: "基于 <code>TicketTriage</code> 的结构化输出",
            btnRunTriage: "执行分诊",
            approvalsSub: "主管 HITL 审批队列（租户隔离）",
            btnRefresh: "刷新",
            memorySub: "<code>CustomerMemorySidecar</code>（跨会话持久化记忆）",
            tracesSub: "<code>openhusky-otel</code> 调用链瀑布图 (<code>openhusky.tenant.id</code>)",
            skillPrefix: "技能：",
            probing403: "正在探测跨租户会话隔离拦截...",
            probeResultTitle: "安全越权探测结果: HTTP ",
            probeTriedAccess: "调用方",
            probeTriedThread: "尝试越权访问",
            probeThreadWord: "的会话",
            btnDismiss: "关闭",
            runningTriage: "正在执行结构化 TicketTriage 分诊...",
            metricCategory: "工单分类",
            metricSeverity: "严重程度",
            metricSentiment: "客户情绪",
            metricConfidence: "置信度",
            metricSupervisor: "需要主管审批",
            supervisorYes: "是（HITL 审批拦截）",
            supervisorNo: "否",
            metricCitedPolicies: "引用政策条款",
            metricRecAction: "建议处理方案",
            noPendingApprovals: "当前租户暂无待处理的主管审批：",
            supervisorApprovalTitle: "主管审批：",
            approvalTargetLabel: "关联单号",
            approvalAmountLabel: "涉及金额",
            approvalReasonLabel: "申请原因",
            sessionLabel: "会话：",
            userLabel: "用户：",
            executedActionsTitle: "已执行敏感操作审计日志",
            noMemorySaved: "当前客户暂无跨会话记忆：",
            noTracesRecorded: "当前租户暂无 OTel 链路数据：",
            traceWord: "链路",
            spansWord: "个 Span",
            inOutFmt: (i, o) => `${i} 输入 / ${o} 输出`,
            statusMap: {
                "PAID": "已支付",
                "CREDITED": "已抵扣 (CREDITED)",
                "DELIVERED": "已签收",
                "REFUNDED": "已退款 (REFUNDED)",
                "OPEN": "处理中",
                "WAITING": "等待回复",
                "RESOLVED": "已解决",
                "AWAITING SUPERVISOR": "等待主管审批"
            },
            modalTitle: "模型与 API Key 配置",
            modalSubtitle: "在离线脚本演示与您自己的真实大模型（BYOK）之间自由切换",
            modalModeLabel: "运行模式",
            modeMockBtn: "离线演示（脚本模拟）",
            modeLiveBtn: "真实大模型（BYOK）",
            byokMockInfo: "当前运行确定性离线演示模式，无需 API Key。切换到上方「真实大模型（BYOK）」即可立即接入您自己的模型。",
            labelProvider: "模型提供商",
            labelModelId: "模型 ID",
            labelBaseUrl: "接口地址 (Base URL)",
            labelApiKey: "API Key 密钥",
            privacyNote: "🔒 仅保存在当前浏览器 localStorage，服务端绝不落盘或共享。",
            btnTestConn: "测试连接",
            btnResetOffline: "恢复离线演示",
            btnCancel: "取消",
            btnSaveApply: "保存并应用",
            testingConn: "正在测试模型连通性...",
            testConnOk: (p, m, ms) => `✓ 连接成功 · ${p}/${m} (${ms}ms)`,
            testConnErr: (msg) => `✕ ${msg}`,
            errApiKeyRequired: "请填写真实大模型模式的 API Key。",
            errBaseUrlRequired: "使用 OpenAI 兼容模式时请填写有效的 http(s) Base URL。",
            providerNames: {
                "deepseek": "DeepSeek",
                "openai": "OpenAI (Chat Completions)",
                "openai-responses": "OpenAI Responses",
                "anthropic": "Anthropic Claude",
                "gemini": "Google Gemini",
                "openai-compat": "OpenAI 兼容接口（自定义 Base URL）"
            }
        }
    };

    function detectInitialLang() {
        try {
            const saved = localStorage.getItem(LANG_STORAGE_KEY);
            if (saved === "zh" || saved === "en") return saved;
        } catch (_) {}
        return (navigator.language || "").toLowerCase().startsWith("zh") ? "zh" : "en";
    }

    function loadLlmConfig() {
        const def = {
            mode: "mock",
            provider: "deepseek",
            baseUrl: PROVIDER_DEFAULTS.deepseek.baseUrl,
            model: PROVIDER_DEFAULTS.deepseek.model,
            apiKey: ""
        };
        try {
            const raw = localStorage.getItem(LLM_STORAGE_KEY);
            if (!raw) return def;
            const parsed = JSON.parse(raw);
            if (!parsed || typeof parsed !== "object") return def;
            const provider = PROVIDER_DEFAULTS[parsed.provider] ? parsed.provider : def.provider;
            return {
                mode: parsed.mode === "live" && parsed.apiKey ? "live" : "mock",
                provider,
                baseUrl: parsed.baseUrl || PROVIDER_DEFAULTS[provider].baseUrl,
                model: parsed.model || PROVIDER_DEFAULTS[provider].model,
                apiKey: parsed.apiKey || ""
            };
        } catch (_) {
            return def;
        }
    }

    function saveLlmConfig(cfg) {
        try {
            localStorage.setItem(LLM_STORAGE_KEY, JSON.stringify(cfg));
        } catch (_) {}
    }

    // ==================== STATE ====================
    const state = {
        lang: detectInitialLang(),
        llm: loadLlmConfig(),
        modalMode: "mock",
        status: null,
        shop: {
            catalog: [],
            cart: { items: [], total: 0, itemCount: 0 },
            orders: [],
            highlightedSkus: [],
            highlightReason: "",
            category: "All",
            search: "",
            selectedCompare: new Set(["HG-AUD-PULSE", "HG-AUD-STUDIO"]),
            threadId: "shop-" + cryptoRandom(),
            running: false,
            mobilePane: "storefront",
            pendingApprovalCount: 0,
            pdpSku: null,
            pdpDetail: null,
            pdpSelectedColor: "",
            pdpSelectedSize: "",
            pdpQty: 1,
            pdpJustAdded: false
        },
        support: {
            tenants: [],
            activeTenantId: "nimbus-cloud",
            activeCustomerId: "cust-acme-ops",
            activeTicketIdByTenant: {},
            ordersByTenant: {},
            pendingApprovalsCountByTenant: {},
            leftTab: "inbox",
            activeOpsTab: "customer",
            threadsByTenant: {},
            chatsByThread: {},
            running: false,
            activeCitation: null,
            mobilePane: "chat"
        }
    };

    function t(key) {
        const dict = I18N[state.lang] || I18N.en;
        return dict[key] !== undefined ? dict[key] : I18N.en[key];
    }

    function cryptoRandom() {
        return Math.random().toString(36).slice(2, 10);
    }

    function buildLlmHeaders(extraHeaders) {
        const headers = Object.assign({}, extraHeaders || {});
        headers["X-OpenHusky-Lang"] = state.lang;
        if (state.llm.mode === "live" && state.llm.apiKey) {
            headers["X-OpenHusky-Provider"] = state.llm.provider;
            if (state.llm.baseUrl) headers["X-OpenHusky-Base-Url"] = state.llm.baseUrl;
            if (state.llm.model) headers["X-OpenHusky-Model"] = state.llm.model;
            headers["X-OpenHusky-Api-Key"] = state.llm.apiKey;
        }
        return headers;
    }

    function isMobileViewport() {
        return window.innerWidth <= 960;
    }

    function formatTime(dateObj) {
        const d = dateObj || new Date();
        return d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
    }

    function initialsOf(name) {
        const clean = String(name || "?").replace(/·.*$/, "").trim();
        const parts = clean.split(/\s+/).filter(Boolean);
        if (parts.length >= 2) return (parts[0][0] + parts[1][0]).toUpperCase();
        return clean.slice(0, 2).toUpperCase() || "?";
    }

    function colorToCss(colorName) {
        const map = {
            glacier: "#bae6fd", cobalt: "#2563eb", obsidian: "#0f172a", volt: "#a3e635",
            chalk: "#f8fafc", slate: "#64748b", sand: "#d6c7b2", cloud: "#f1f5f9",
            white: "#ffffff", midnight: "#1e293b", moss: "#3f6212", olive: "#4d7c0f",
            terracotta: "#c2410c", basalt: "#334155", charcoal: "#1f2937", canyon: "#b45309",
            rust: "#9a3412", coral: "#fb7185", electric: "#a3e635", arctic: "#e0f2fe",
            pearl: "#f3f4f6", silver: "#cbd5e1", warm: "#d6d3d1", navy: "#1e3a8a",
            graphite: "#374151", matte: "#4b5563", cyan: "#06b6d4", stealth: "#111827",
            black: "#18181b", space: "#475569", gray: "#6b7280", anodized: "#94a3b8"
        };
        const tokens = String(colorName || "").toLowerCase().split(/[\s/]+/);
        const hits = [];
        for (const tok of tokens) {
            if (map[tok] && !hits.includes(map[tok])) hits.push(map[tok]);
        }
        if (hits.length >= 2) return `linear-gradient(135deg, ${hits[0]} 50%, ${hits[1]} 50%)`;
        if (hits.length === 1) return hits[0];
        return "#94a3b8";
    }

    function starsHtml(rating) {
        const full = Math.round(Number(rating || 0));
        return "★".repeat(Math.max(0, Math.min(5, full))) + "☆".repeat(Math.max(0, 5 - full));
    }

    function statusTagClass(status) {
        const s = String(status || "").toUpperCase();
        if (s === "REFUNDED" || s === "CREDITED" || s === "RESOLVED" || s === "CONFIRMED") return "tag-success";
        if (s === "AWAITING SUPERVISOR" || s === "WAITING") return "tag-warning";
        if (s === "OPEN" || s === "PAID" || s === "DELIVERED") return "tag-info";
        return "tag-neutral";
    }

    function translateStatus(status) {
        const key = String(status || "").toUpperCase();
        const map = t("statusMap") || {};
        return map[key] || status || "";
    }

    // ==================== SAFE MARKDOWN RENDERER ====================
    function renderInlineMd(escapedText) {
        return escapedText
            .replace(/`([^`]+)`/g, "<code>$1</code>")
            .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
    }

    function renderMarkdownSafe(mdText, enableCitations) {
        const lines = String(mdText || "").replace(/\r\n/g, "\n").split("\n");
        const out = [];
        let i = 0;

        function withCitations(rawHtml) {
            if (!enableCitations) return rawHtml;
            return rawHtml.replace(/\[([^\]]+)\]/g, (_, c) =>
                `<button class="cite-pill" type="button" data-cite="${esc(c)}">[${esc(c)}]</button>`);
        }

        function isTableStart(idx) {
            return idx + 1 < lines.length
                && lines[idx].trim().startsWith("|")
                && /^\s*\|?[\s:-]+\|/.test(lines[idx + 1]);
        }

        function isBlockStart(idx) {
            const cur = lines[idx].trim();
            return !cur
                || isTableStart(idx)
                || /^```/.test(cur)
                || /^#{1,6}(?:\s+|$)/.test(cur)
                || /^([-*_])\1{2,}$/.test(cur)
                || /^[-*]\s+/.test(cur)
                || /^\d+\.\s+/.test(cur);
        }

        while (i < lines.length) {
            const startIdx = i;
            const line = lines[i];
            const trimmed = line.trim();

            if (!trimmed) {
                i++;
                continue;
            }

            // Fenced code block
            if (/^```/.test(trimmed)) {
                i++;
                const codeLines = [];
                while (i < lines.length && !/^```/.test(lines[i].trim())) {
                    codeLines.push(lines[i]);
                    i++;
                }
                if (i < lines.length && /^```/.test(lines[i].trim())) {
                    i++;
                }
                out.push(`<pre class="md-code-block"><code>${esc(codeLines.join("\n"))}</code></pre>`);
                continue;
            }

            // GFM Table (requires header + separator row)
            if (isTableStart(i)) {
                const parseRow = row => row.trim().replace(/^\|/, "").replace(/\|$/, "").split("|").map(c => c.trim());
                const headers = parseRow(trimmed);
                i += 2; // skip header & separator
                const rows = [];
                while (i < lines.length && lines[i].trim().startsWith("|")) {
                    rows.push(parseRow(lines[i]));
                    i++;
                }
                out.push(`<div class="md-table-wrap"><table class="md-table"><thead><tr>${
                    headers.map(h => `<th>${withCitations(renderInlineMd(esc(h)))}</th>`).join("")
                }</tr></thead><tbody>${
                    rows.map(r => `<tr>${headers.map((_, idx) => `<td>${withCitations(renderInlineMd(esc(r[idx] || "")))}</td>`).join("")}</tr>`).join("")
                }</tbody></table></div>`);
                continue;
            }

            // Horizontal rule
            if (/^([-*_])\1{2,}$/.test(trimmed)) {
                out.push(`<hr class="md-hr" />`);
                i++;
                continue;
            }

            // Heading (tolerates streaming prefix like "## " before title arrives)
            const hMatch = trimmed.match(/^(#{1,6})(?:\s+(.*))?$/);
            if (hMatch) {
                const level = Math.min(4, hMatch[1].length);
                const headingBody = (hMatch[2] || "").trim();
                if (headingBody) {
                    out.push(`<h${level}>${withCitations(renderInlineMd(esc(headingBody)))}</h${level}>`);
                }
                i++;
                continue;
            }

            // Unordered list
            if (/^[-*]\s+/.test(trimmed)) {
                const items = [];
                while (i < lines.length && /^\s*[-*]\s+/.test(lines[i])) {
                    const itemText = lines[i].trim().replace(/^[-*]\s+/, "");
                    items.push(`<li>${withCitations(renderInlineMd(esc(itemText)))}</li>`);
                    i++;
                }
                out.push(`<ul>${items.join("")}</ul>`);
                continue;
            }

            // Ordered list
            if (/^\d+\.\s+/.test(trimmed)) {
                const items = [];
                while (i < lines.length && /^\s*\d+\.\s+/.test(lines[i])) {
                    const itemText = lines[i].trim().replace(/^\d+\.\s+/, "");
                    items.push(`<li>${withCitations(renderInlineMd(esc(itemText)))}</li>`);
                    i++;
                }
                out.push(`<ol>${items.join("")}</ol>`);
                continue;
            }

            // Paragraph (always consumes at least the current line so partial streaming tokens like "|" never stall)
            const pLines = [];
            while (i < lines.length) {
                if (pLines.length > 0 && isBlockStart(i)) {
                    break;
                }
                pLines.push(withCitations(renderInlineMd(esc(lines[i]))));
                i++;
            }
            if (pLines.length) {
                out.push(`<p>${pLines.join("<br/>")}</p>`);
            }

            // Hard termination invariant
            if (i === startIdx) {
                i++;
            }
        }

        return `<div class="md-doc">${out.join("")}</div>`;
    }

    // ==================== INIT & SWITCHER ====================
    async function init() {
        bindGlobalEvents();
        applyI18n();
        setShopMobilePane(state.shop.mobilePane);
        setSupportMobilePane(state.support.mobilePane);
        await loadStatus();
        renderModeBadge();
        await Promise.all([loadShopState(), loadSupportTenants()]);
        renderShopAll();
        renderSupportAll();
        refreshSupportOps();
    }

    function bindGlobalEvents() {
        document.querySelectorAll(".switcher-btn").forEach(btn => {
            btn.addEventListener("click", () => {
                const target = btn.dataset.demo;
                document.querySelectorAll(".switcher-btn").forEach(b => b.classList.toggle("active", b === btn));
                document.querySelectorAll(".demo-view").forEach(v => v.classList.toggle("active", v.id === "demo-" + target));
            });
        });

        document.querySelectorAll(".lang-btn").forEach(btn => {
            btn.addEventListener("click", () => setLanguage(btn.dataset.lang));
        });

        bindModalEvents();
        bindPdpModalEvents();
        bindShopEvents();
        bindSupportEvents();
    }

    function setLanguage(lang) {
        state.lang = lang === "zh" ? "zh" : "en";
        try {
            localStorage.setItem(LANG_STORAGE_KEY, state.lang);
        } catch (_) {}
        applyI18n();
        renderModeBadge();
        renderShopAll();
        if (state.shop.pdpSku) renderPdpModal();
        renderSupportTenantButtons();
        renderSupportAll();
        refreshSupportOps();
    }

    function applyI18n() {
        document.documentElement.lang = state.lang === "zh" ? "zh-CN" : "en";
        document.title = t("pageTitle");

        document.querySelectorAll(".lang-btn").forEach(btn => {
            btn.classList.toggle("active", btn.dataset.lang === state.lang);
        });

        document.querySelectorAll("[data-i18n]").forEach(el => {
            const key = el.dataset.i18n;
            const val = t(key);
            if (typeof val === "string") el.textContent = val;
        });

        document.querySelectorAll("[data-i18n-html]").forEach(el => {
            const key = el.dataset.i18nHtml;
            const val = t(key);
            if (typeof val === "string") el.innerHTML = val;
        });

        document.querySelectorAll("[data-i18n-placeholder]").forEach(el => {
            const key = el.dataset.i18nPlaceholder;
            const val = t(key);
            if (typeof val === "string") el.placeholder = val;
        });

        const chips = t("shopChips") || [];
        document.querySelectorAll("#shop-prompt-chips .chip-btn").forEach((btn, idx) => {
            const promptText = chips[idx] || btn.dataset.prompt;
            btn.dataset.prompt = promptText;
            btn.textContent = promptText;
        });

        const providerSelect = document.getElementById("byok-provider");
        const pNames = t("providerNames") || {};
        Array.from(providerSelect.options).forEach(opt => {
            if (pNames[opt.value]) opt.textContent = pNames[opt.value];
        });
    }

    async function loadStatus() {
        try {
            const res = await fetch("/api/status");
            state.status = await res.json();
        } catch (_) {
            state.status = { mode: "mock", live: false, label: "Offline Demo" };
        }
    }

    function renderModeBadge() {
        const badge = document.getElementById("llm-mode-badge");
        const label = document.getElementById("llm-mode-label");
        if (state.llm.mode === "live" && state.llm.apiKey) {
            const modelName = state.llm.model || PROVIDER_DEFAULTS[state.llm.provider]?.model || state.llm.provider;
            label.textContent = `${t("livePrefix")} · ${modelName}`;
            badge.className = "mode-badge mode-live mode-btn";
        } else if (state.status && state.status.live) {
            label.textContent = state.status.label || `${t("livePrefix")} · ${state.status.model}`;
            badge.className = "mode-badge mode-live mode-btn";
        } else {
            label.textContent = t("offlineDemo");
            badge.className = "mode-badge mode-mock mode-btn";
        }
    }

    // ==================== BYOK MODAL ====================
    function bindModalEvents() {
        const modal = document.getElementById("llm-settings-modal");
        document.getElementById("llm-mode-badge").addEventListener("click", openLlmModal);
        document.getElementById("btn-modal-close").addEventListener("click", closeLlmModal);
        document.getElementById("btn-byok-cancel").addEventListener("click", closeLlmModal);

        modal.addEventListener("click", e => {
            if (e.target === modal) closeLlmModal();
        });
        document.addEventListener("keydown", e => {
            if (e.key === "Escape") {
                if (!modal.classList.contains("hidden")) closeLlmModal();
                const pdp = document.getElementById("product-detail-modal");
                if (pdp && !pdp.classList.contains("hidden")) closePdpModal();
            }
        });

        document.querySelectorAll("#byok-mode-switcher .mode-opt-btn").forEach(btn => {
            btn.addEventListener("click", () => setModalMode(btn.dataset.mode));
        });

        document.getElementById("byok-provider").addEventListener("change", e => {
            const p = e.target.value;
            const defaults = PROVIDER_DEFAULTS[p];
            if (defaults) {
                document.getElementById("byok-base-url").value = defaults.baseUrl;
                document.getElementById("byok-model").value = defaults.model;
            }
            hideTestResult();
        });

        document.getElementById("btn-toggle-key-vis").addEventListener("click", () => {
            const input = document.getElementById("byok-api-key");
            input.type = input.type === "password" ? "text" : "password";
        });

        document.getElementById("btn-byok-test").addEventListener("click", testByokConnection);
        document.getElementById("btn-byok-save").addEventListener("click", saveByokModal);
        document.getElementById("btn-byok-reset").addEventListener("click", resetByokToOffline);
    }

    function openLlmModal() {
        state.modalMode = state.llm.mode === "live" && state.llm.apiKey ? "live" : "mock";
        document.getElementById("byok-provider").value = state.llm.provider || "deepseek";
        document.getElementById("byok-base-url").value = state.llm.baseUrl || PROVIDER_DEFAULTS[state.llm.provider || "deepseek"].baseUrl;
        document.getElementById("byok-model").value = state.llm.model || PROVIDER_DEFAULTS[state.llm.provider || "deepseek"].model;
        document.getElementById("byok-api-key").value = state.llm.apiKey || "";
        document.getElementById("byok-api-key").type = "password";
        setModalMode(state.modalMode);
        hideTestResult();
        document.getElementById("llm-settings-modal").classList.remove("hidden");
    }

    function closeLlmModal() {
        document.getElementById("llm-settings-modal").classList.add("hidden");
    }

    function setModalMode(mode) {
        state.modalMode = mode === "live" ? "live" : "mock";
        document.querySelectorAll("#byok-mode-switcher .mode-opt-btn").forEach(b => {
            b.classList.toggle("active", b.dataset.mode === state.modalMode);
        });
        document.getElementById("byok-mock-info").classList.toggle("hidden", state.modalMode === "live");
        document.getElementById("byok-fields-group").classList.toggle("hidden", state.modalMode !== "live");
    }

    function hideTestResult() {
        const el = document.getElementById("byok-test-result");
        el.className = "test-result hidden";
        el.textContent = "";
    }

    function showTestResult(kind, text) {
        const el = document.getElementById("byok-test-result");
        el.className = "test-result " + kind;
        el.textContent = text;
    }

    function readModalForm() {
        const provider = document.getElementById("byok-provider").value;
        const baseUrl = document.getElementById("byok-base-url").value.trim();
        const model = document.getElementById("byok-model").value.trim();
        const apiKey = document.getElementById("byok-api-key").value.trim();
        return { mode: state.modalMode, provider, baseUrl, model, apiKey };
    }

    async function testByokConnection() {
        const form = readModalForm();
        if (!form.apiKey) {
            showTestResult("err", t("errApiKeyRequired"));
            return;
        }
        if (form.provider === "openai-compat" && !form.baseUrl) {
            showTestResult("err", t("errBaseUrlRequired"));
            return;
        }
        showTestResult("pending", t("testingConn"));
        try {
            const res = await fetch("/api/llm/test", {
                method: "POST",
                headers: { "Content-Type": "application/json", "X-OpenHusky-Lang": state.lang },
                body: JSON.stringify({
                    provider: form.provider,
                    baseUrl: form.baseUrl,
                    model: form.model,
                    apiKey: form.apiKey
                })
            });
            const data = await res.json().catch(() => ({}));
            if (res.ok && data.ok) {
                showTestResult("ok", t("testConnOk")(data.provider, data.model, data.latencyMs));
            } else {
                showTestResult("err", t("testConnErr")(data.error || ("HTTP " + res.status)));
            }
        } catch (err) {
            showTestResult("err", t("testConnErr")(err.message));
        }
    }

    function saveByokModal() {
        const form = readModalForm();
        if (form.mode === "live") {
            if (!form.apiKey) {
                showTestResult("err", t("errApiKeyRequired"));
                return;
            }
            if (form.provider === "openai-compat" && !form.baseUrl) {
                showTestResult("err", t("errBaseUrlRequired"));
                return;
            }
            state.llm = form;
        } else {
            state.llm = {
                mode: "mock",
                provider: form.provider,
                baseUrl: form.baseUrl,
                model: form.model,
                apiKey: form.apiKey
            };
        }
        saveLlmConfig(state.llm);
        renderModeBadge();
        closeLlmModal();
    }

    function resetByokToOffline() {
        state.llm = {
            mode: "mock",
            provider: state.llm.provider || "deepseek",
            baseUrl: state.llm.baseUrl || PROVIDER_DEFAULTS.deepseek.baseUrl,
            model: state.llm.model || PROVIDER_DEFAULTS.deepseek.model,
            apiKey: ""
        };
        saveLlmConfig(state.llm);
        renderModeBadge();
        closeLlmModal();
    }

    // ==================== AG-UI SSE STREAM PARSER ====================
    async function streamAgUiRun(url, payload, headers, onEvent, signal) {
        const resp = await fetch(url, {
            method: "POST",
            headers: Object.assign({ "Content-Type": "application/json", "Accept": "text/event-stream" }, buildLlmHeaders(headers)),
            body: JSON.stringify(payload),
            signal
        });

        const contentType = resp.headers.get("content-type") || "";
        if (!resp.ok || contentType.includes("application/json")) {
            const json = await resp.json().catch(() => ({ error: "HTTP " + resp.status }));
            const err = new Error(json.error || ("HTTP " + resp.status));
            err.status = resp.status;
            err.payload = json;
            throw err;
        }

        const reader = resp.body.getReader();
        const decoder = new TextDecoder();
        let buffer = "";

        while (true) {
            const { value, done } = await reader.read();
            if (done) break;
            buffer += decoder.decode(value, { stream: true });
            const frames = buffer.split("\n\n");
            buffer = frames.pop() || "";
            for (const frame of frames) {
                for (const line of frame.split("\n")) {
                    if (!line.startsWith("data:")) continue;
                    const raw = line.slice(5).trim();
                    if (!raw || raw === "[DONE]") continue;
                    try {
                        onEvent(JSON.parse(raw));
                    } catch (_) {
                        // ignore partial keepalive frames
                    }
                }
            }
        }
    }

    // ==================== DEMO 1: SHOP COPILOT & PDP ====================
    function bindShopEvents() {
        document.querySelectorAll("#shop-categories .pill-btn").forEach(btn => {
            btn.addEventListener("click", () => {
                state.shop.category = btn.dataset.cat;
                document.querySelectorAll("#shop-categories .pill-btn").forEach(b => b.classList.toggle("active", b === btn));
                renderShopCatalog();
            });
        });

        document.getElementById("shop-search-input").addEventListener("input", e => {
            state.shop.search = e.target.value;
            renderShopCatalog();
        });

        document.getElementById("btn-dismiss-hero").addEventListener("click", () => {
            document.getElementById("shop-hero-banner").classList.add("hidden");
        });
        document.getElementById("btn-hero-top-picks").addEventListener("click", () => {
            state.shop.category = "All";
            state.shop.search = "";
            document.getElementById("shop-search-input").value = "";
            document.querySelectorAll("#shop-categories .pill-btn").forEach(b => b.classList.toggle("active", b.dataset.cat === "All"));
            renderShopCatalog();
            const grid = document.getElementById("shop-catalog-grid");
            if (grid) grid.scrollIntoView({ behavior: "smooth", block: "start" });
        });
        document.getElementById("btn-hero-ask-stylist").addEventListener("click", () => {
            if (isMobileViewport()) setShopMobilePane("copilot");
            if (!state.shop.running) {
                sendShopMessage(t("heroStylistPrompt"));
            } else {
                document.getElementById("shop-chat-input").focus();
            }
        });

        document.getElementById("btn-toggle-cart").addEventListener("click", () => {
            document.getElementById("shop-cart-drawer").classList.toggle("hidden");
        });
        document.getElementById("btn-close-cart").addEventListener("click", () => {
            document.getElementById("shop-cart-drawer").classList.add("hidden");
        });
        document.getElementById("btn-toggle-orders").addEventListener("click", () => {
            document.getElementById("shop-orders-drawer").classList.toggle("hidden");
        });
        document.getElementById("btn-close-orders").addEventListener("click", () => {
            document.getElementById("shop-orders-drawer").classList.add("hidden");
        });
        document.getElementById("btn-close-compare").addEventListener("click", () => {
            document.getElementById("shop-comparison-panel").classList.add("hidden");
        });

        document.getElementById("btn-cart-clear").addEventListener("click", async () => {
            const snap = await postJson("/shop/api/cart/clear", {});
            applyShopSnapshot(snap);
        });
        document.getElementById("btn-cart-checkout").addEventListener("click", async () => {
            if (!state.shop.cart.items.length) return;
            const res = await postJson("/shop/api/checkout", {});
            applyShopSnapshot(res.snapshot);
            document.getElementById("shop-cart-drawer").classList.add("hidden");
            document.getElementById("shop-orders-drawer").classList.remove("hidden");
            showShopMobileJumpBanner(t("jumpToCopilotCart"));
        });

        document.getElementById("btn-compare-selected").addEventListener("click", runStructuredComparison);

        document.querySelectorAll("#shop-mobile-pane-bar .mobile-pane-tab").forEach(btn => {
            btn.addEventListener("click", () => setShopMobilePane(btn.dataset.shopPane));
        });
        document.getElementById("btn-shop-jump-copilot").addEventListener("click", () => {
            setShopMobilePane("copilot");
        });

        document.querySelectorAll("#shop-prompt-chips .chip-btn").forEach(btn => {
            btn.addEventListener("click", () => sendShopMessage(btn.dataset.prompt));
        });

        document.getElementById("shop-chat-form").addEventListener("submit", e => {
            e.preventDefault();
            const input = document.getElementById("shop-chat-input");
            const text = input.value.trim();
            if (!text || state.shop.running) return;
            input.value = "";
            sendShopMessage(text);
        });

        document.getElementById("btn-quick-steer").addEventListener("click", () => {
            steerShopRun(t("quickSteerPrompt"));
        });
        document.getElementById("btn-shop-abort").addEventListener("click", () => {
            postJson("/shop/agui/abort", { threadId: state.shop.threadId, reason: "User stopped run" }).catch(() => {});
        });
        document.getElementById("btn-shop-new-chat").addEventListener("click", () => {
            state.shop.threadId = "shop-" + cryptoRandom();
            state.shop.pendingApprovalCount = 0;
            updateShopMobileIndicators();
            document.getElementById("shop-chat-stream").innerHTML = "";
        });
    }

    function bindPdpModalEvents() {
        const modal = document.getElementById("product-detail-modal");
        document.getElementById("btn-pdp-close").addEventListener("click", closePdpModal);
        modal.addEventListener("click", e => {
            if (e.target === modal) closePdpModal();
        });
    }

    async function openProductDetailModal(sku) {
        const prod = state.shop.catalog.find(item => item.sku === sku);
        if (!prod) return;
        state.shop.pdpSku = sku;
        state.shop.pdpDetail = { product: prod, reviews: null, relatedProducts: null };
        state.shop.pdpSelectedColor = (prod.colors && prod.colors[0]) || "";
        state.shop.pdpSelectedSize = (prod.sizes && prod.sizes[0]) || "";
        state.shop.pdpQty = 1;
        state.shop.pdpJustAdded = false;

        renderPdpModal();
        document.getElementById("product-detail-modal").classList.remove("hidden");

        try {
            const res = await fetch("/shop/api/products/" + encodeURIComponent(sku));
            if (res.ok) {
                const detail = await res.json();
                if (state.shop.pdpSku === sku) {
                    state.shop.pdpDetail = detail;
                    renderPdpModal();
                }
            }
        } catch (_) {
            // optimistic view remains visible
        }
    }

    function closePdpModal() {
        state.shop.pdpSku = null;
        document.getElementById("product-detail-modal").classList.add("hidden");
    }

    function renderPdpModal() {
        const detail = state.shop.pdpDetail;
        if (!detail || !detail.product) return;
        const p = detail.product;
        const loc = localizedProduct(p);

        document.getElementById("pdp-breadcrumb-cat").textContent = loc.category;
        document.getElementById("pdp-breadcrumb-sku").textContent = p.sku;

        const hasDiscount = Number(p.originalPrice || 0) > Number(p.price || 0);
        const savings = hasDiscount ? Math.round(Number(p.originalPrice) - Number(p.price)) : 0;
        const isLowStock = Number(p.stock) <= 7;
        const isCompared = state.shop.selectedCompare.has(p.sku);

        const colorsHtml = (p.colors && p.colors.length) ? `
            <div class="pdp-option-group">
                <div class="pdp-option-label">${esc(t("pdpColorLabel"))}: <span class="muted-text">${esc(state.shop.pdpSelectedColor)}</span></div>
                <div class="pdp-option-pills">
                    ${p.colors.map(c => `
                        <button class="pdp-pill ${c === state.shop.pdpSelectedColor ? "active" : ""}" data-pdp-color="${esc(c)}" type="button">
                            <span class="swatch-dot" style="background:${colorToCss(c)}; vertical-align:middle; margin-right:5px;"></span>${esc(c)}
                        </button>
                    `).join("")}
                </div>
            </div>
        ` : "";

        const sizesHtml = (p.sizes && p.sizes.length) ? `
            <div class="pdp-option-group">
                <div class="pdp-option-label">${esc(t("pdpSizeLabel"))}: <span class="muted-text">${esc(state.shop.pdpSelectedSize)}</span></div>
                <div class="pdp-option-pills">
                    ${p.sizes.map(s => `
                        <button class="pdp-pill ${s === state.shop.pdpSelectedSize ? "active" : ""}" data-pdp-size="${esc(s)}" type="button">${esc(s)}</button>
                    `).join("")}
                </div>
            </div>
        ` : "";

        const reviews = detail.reviews;
        const reviewsHtml = reviews === null
            ? `<div class="muted-text">${esc(t("pdpLoadingReviews"))}</div>`
            : reviews.map(r => `
                <div class="review-card">
                    <div class="review-card-top">
                        <div class="review-author-wrap">
                            <span class="review-avatar">${esc(initialsOf(r.author))}</span>
                            <div>
                                <div style="font-weight:700; font-size:12px;">${esc(r.author)}</div>
                                <div class="muted-text" style="font-size:10.5px;">${esc(t("pdpVerifiedPurchase"))} · ${esc(r.date)}</div>
                            </div>
                        </div>
                        <span class="stars-visual">${starsHtml(r.stars)}</span>
                    </div>
                    <div class="review-title">${esc(r.title)}</div>
                    <div class="review-comment">${esc(r.comment)}</div>
                </div>
            `).join("");

        const related = detail.relatedProducts || [];
        const relatedHtml = related.length ? `
            <div class="pdp-related-section">
                <h4 class="pdp-section-title">${esc(t("pdpRelatedTitle"))}</h4>
                <div class="pdp-related-grid">
                    ${related.map(rel => {
                        const rLoc = localizedProduct(rel);
                        return `
                            <button class="related-card" data-pdp-related="${esc(rel.sku)}" type="button">
                                <img src="${esc(rel.imageUrl)}" alt="${esc(rLoc.title)}" loading="lazy" />
                                <div style="min-width:0;">
                                    <div style="font-weight:700; font-size:12px; white-space:nowrap; overflow:hidden; text-overflow:ellipsis;">${esc(rLoc.title)}</div>
                                    <div class="muted-text" style="font-size:11px;">⭐ ${rel.rating.toFixed(1)} · <strong>$${rel.price.toFixed(2)}</strong></div>
                                </div>
                            </button>
                        `;
                    }).join("")}
                </div>
            </div>
        ` : "";

        const body = document.getElementById("pdp-modal-body");
        body.innerHTML = `
            <div class="pdp-hero-grid">
                <div class="pdp-media-col">
                    <div class="pdp-image-frame">
                        <img src="${esc(p.imageUrl)}" alt="${esc(loc.title)}" />
                        <div class="product-badge-stack">
                            ${loc.badge ? `<span class="merch-badge">${esc(loc.badge)}</span>` : ""}
                            ${hasDiscount ? `<span class="savings-badge">${esc(t("savePrefix"))}${savings}</span>` : ""}
                        </div>
                    </div>
                    <div class="pdp-trust-strip">
                        <div class="pdp-trust-box">🚚 ${esc(loc.shippingEta)}</div>
                        <div class="pdp-trust-box">🛡️ ${esc(loc.warranty)}</div>
                    </div>
                </div>

                <div class="pdp-info-col">
                    <div class="pdp-brand-sku">
                        <span class="product-brand-line">${esc(loc.brandLine)}</span>
                        <span class="stock-pill ${isLowStock ? "stock-low" : "stock-ok"}">
                            ${isLowStock ? esc(t("onlyLeftInStock")(p.stock)) : esc(t("inStockShipsToday"))}
                        </span>
                    </div>
                    <h3 id="pdp-modal-title" class="pdp-title">${esc(loc.title)}</h3>
                    <div class="product-rating-row">
                        <span class="stars-visual">${starsHtml(p.rating)}</span>
                        <span class="rating-num">${esc(t("pdpReviewsCount")(p.rating, p.reviewCount))}</span>
                    </div>
                    <div class="pdp-price-bar">
                        <span class="pdp-price">$${p.price.toFixed(2)}</span>
                        ${hasDiscount ? `<span class="pdp-orig-price">$${Number(p.originalPrice).toFixed(2)}</span>` : ""}
                        ${hasDiscount ? `<span class="savings-badge">${esc(t("savePrefix"))}${savings}</span>` : ""}
                    </div>
                    <p class="pdp-desc">${esc(loc.desc)}</p>

                    ${colorsHtml}
                    ${sizesHtml}

                    <div class="pdp-purchase-row">
                        <div class="qty-stepper" aria-label="Quantity">
                            <button class="qty-stepper-btn" id="btn-pdp-qty-dec" type="button">−</button>
                            <span class="qty-stepper-val">${state.shop.pdpQty}</span>
                            <button class="qty-stepper-btn" id="btn-pdp-qty-inc" type="button">+</button>
                        </div>
                        <button id="btn-pdp-add-cart" class="btn ${state.shop.pdpJustAdded ? "btn-success" : "btn-primary"} pdp-add-btn" type="button">
                            ${state.shop.pdpJustAdded ? esc(t("pdpAddedFeedback")) : `${esc(t("pdpAddToCart"))} — $${(p.price * state.shop.pdpQty).toFixed(2)}`}
                        </button>
                    </div>

                    <div class="pdp-secondary-row">
                        <button id="btn-pdp-ask-copilot" class="btn btn-secondary btn-sm" type="button">${esc(t("pdpAskCopilot"))}</button>
                        <button id="btn-pdp-toggle-compare" class="btn btn-ghost btn-sm" type="button">
                            ${isCompared ? esc(t("compareAddedLabel")) : "+ " + esc(t("compareCheckLabel"))}
                        </button>
                    </div>
                </div>
            </div>

            <div class="pdp-sections-grid">
                <div class="pdp-section-box">
                    <h4 class="pdp-section-title">${esc(t("pdpHighlightsTitle"))}</h4>
                    <ul class="pdp-highlights-list">
                        ${(loc.highlights || []).map(h => `<li>${esc(h)}</li>`).join("")}
                    </ul>
                </div>
                <div class="pdp-section-box">
                    <h4 class="pdp-section-title">${esc(t("pdpSpecsTitle"))}</h4>
                    <table class="spec-zebra-table">
                        <tbody>
                            ${Object.entries(loc.specTable || {}).map(([k, v]) => `
                                <tr><th>${esc(k)}</th><td>${esc(v)}</td></tr>
                            `).join("")}
                        </tbody>
                    </table>
                </div>
            </div>

            <div class="pdp-reviews-section">
                <div class="pdp-reviews-head">
                    <h4 class="pdp-section-title">${esc(t("pdpReviewsTitle"))}</h4>
                    <span class="tag tag-success">⭐ ${esc(t("pdpReviewsCount")(p.rating, p.reviewCount))}</span>
                </div>
                <div class="pdp-reviews-list">${reviewsHtml}</div>
            </div>

            ${relatedHtml}
        `;

        body.querySelectorAll("[data-pdp-color]").forEach(btn => {
            btn.addEventListener("click", () => {
                state.shop.pdpSelectedColor = btn.dataset.pdpColor;
                renderPdpModal();
            });
        });
        body.querySelectorAll("[data-pdp-size]").forEach(btn => {
            btn.addEventListener("click", () => {
                state.shop.pdpSelectedSize = btn.dataset.pdpSize;
                renderPdpModal();
            });
        });
        document.getElementById("btn-pdp-qty-dec").addEventListener("click", () => {
            state.shop.pdpQty = Math.max(1, state.shop.pdpQty - 1);
            state.shop.pdpJustAdded = false;
            renderPdpModal();
        });
        document.getElementById("btn-pdp-qty-inc").addEventListener("click", () => {
            state.shop.pdpQty = Math.min(Math.max(1, p.stock), state.shop.pdpQty + 1);
            state.shop.pdpJustAdded = false;
            renderPdpModal();
        });
        document.getElementById("btn-pdp-add-cart").addEventListener("click", async () => {
            const snap = await postJson("/shop/api/cart/add", { sku: p.sku, quantity: state.shop.pdpQty });
            applyShopSnapshot(snap);
            state.shop.pdpJustAdded = true;
            renderPdpModal();
            setTimeout(() => {
                if (state.shop.pdpSku === p.sku && state.shop.pdpJustAdded) {
                    state.shop.pdpJustAdded = false;
                    renderPdpModal();
                }
            }, 1400);
        });
        document.getElementById("btn-pdp-ask-copilot").addEventListener("click", () => {
            const prompt = t("shopAskProductPrompt")(loc.title, p.sku);
            closePdpModal();
            if (isMobileViewport()) setShopMobilePane("copilot");
            if (state.shop.running) {
                const input = document.getElementById("shop-chat-input");
                if (input) {
                    input.value = prompt;
                    input.focus();
                }
            } else {
                sendShopMessage(prompt);
            }
        });
        document.getElementById("btn-pdp-toggle-compare").addEventListener("click", () => {
            if (state.shop.selectedCompare.has(p.sku)) state.shop.selectedCompare.delete(p.sku);
            else state.shop.selectedCompare.add(p.sku);
            renderShopHeaderCounts();
            renderShopCatalog();
            renderPdpModal();
        });
        body.querySelectorAll("[data-pdp-related]").forEach(btn => {
            btn.addEventListener("click", () => openProductDetailModal(btn.dataset.pdpRelated));
        });
    }

    function setShopMobilePane(pane) {
        const activePane = pane === "copilot" ? "copilot" : "storefront";
        state.shop.mobilePane = activePane;
        document.querySelectorAll("#shop-mobile-pane-bar .mobile-pane-tab").forEach(btn => {
            const isActive = btn.dataset.shopPane === activePane;
            btn.classList.toggle("active", isActive);
            btn.setAttribute("aria-selected", isActive ? "true" : "false");
        });
        const storefrontEl = document.querySelector(".shop-storefront");
        const copilotEl = document.querySelector(".shop-copilot");
        if (storefrontEl) storefrontEl.classList.toggle("mobile-pane-active", activePane === "storefront");
        if (copilotEl) copilotEl.classList.toggle("mobile-pane-active", activePane === "copilot");

        if (activePane === "copilot") {
            const jumpBanner = document.getElementById("shop-mobile-jump-banner");
            if (jumpBanner) jumpBanner.classList.add("hidden");
            requestAnimationFrame(() => {
                const stream = document.getElementById("shop-chat-stream");
                if (stream) stream.scrollTop = stream.scrollHeight;
            });
        }
    }

    function updateShopMobileIndicators() {
        const cartBadge = document.getElementById("mobile-shop-cart-badge");
        if (cartBadge) cartBadge.textContent = state.shop.cart.itemCount || 0;
        const dot = document.getElementById("mobile-shop-activity-dot");
        if (dot) {
            const hasActivity = state.shop.running || state.shop.pendingApprovalCount > 0;
            dot.classList.toggle("hidden", !hasActivity);
            dot.classList.toggle("attention", state.shop.pendingApprovalCount > 0);
        }
    }

    function showShopMobileJumpBanner(message) {
        const banner = document.getElementById("shop-mobile-jump-banner");
        const textEl = document.getElementById("shop-mobile-jump-text");
        if (!banner || !textEl) return;
        if (!isMobileViewport() || state.shop.mobilePane === "copilot") return;
        textEl.textContent = message;
        banner.classList.remove("hidden");
    }

    async function loadShopState() {
        const res = await fetch("/shop/api/state");
        const snap = await res.json();
        applyShopSnapshot(snap);
    }

    function applyShopSnapshot(snap) {
        if (!snap) return;
        if (snap.catalog) state.shop.catalog = snap.catalog;
        if (snap.cart) state.shop.cart = snap.cart;
        if (snap.orders) state.shop.orders = snap.orders;
        if (snap.highlightedSkus) state.shop.highlightedSkus = snap.highlightedSkus;
        if (snap.highlightReason !== undefined) state.shop.highlightReason = snap.highlightReason;
        renderShopAll();
    }

    function applyShopStateDelta(ops) {
        for (const op of ops || []) {
            if (!op.path) continue;
            if (op.path === "/storefront/cart") state.shop.cart = op.value;
            else if (op.path === "/storefront/highlightedSkus") state.shop.highlightedSkus = op.value || [];
            else if (op.path === "/storefront/highlightReason") state.shop.highlightReason = op.value || "";
            else if (op.path === "/storefront/orders") state.shop.orders = op.value || [];
        }
        renderShopAll();
    }

    function localizedProduct(p) {
        const catMap = { "Running": t("catRunning"), "Audio": t("catAudio"), "Desk Tech": t("catDeskTech") };
        if (state.lang !== "zh") {
            return {
                title: p.title,
                desc: p.description,
                specs: p.specs,
                category: p.category,
                badge: p.badge || "",
                brandLine: p.brandLine || "HuskyGear",
                shippingEta: p.shippingEta || "Free 2-Day Express · Ships Today",
                warranty: p.warranty || "30-Day Trial · 1-Year Warranty",
                highlights: p.highlights || [],
                specTable: p.specTable || {}
            };
        }
        const zh = SHOP_ZH_META[p.sku];
        return {
            title: zh ? zh.title : p.title,
            desc: zh ? zh.desc : p.description,
            specs: zh ? zh.specs : p.specs,
            category: catMap[p.category] || p.category,
            badge: (zh && zh.badge) ? zh.badge : (p.badge || ""),
            brandLine: (zh && zh.brandLine) ? zh.brandLine : (p.brandLine || "HuskyGear"),
            shippingEta: (zh && zh.shippingEta) ? zh.shippingEta : (p.shippingEta || ""),
            warranty: (zh && zh.warranty) ? zh.warranty : (p.warranty || ""),
            highlights: (zh && zh.highlights) ? zh.highlights : (p.highlights || []),
            specTable: (zh && zh.specTable) ? zh.specTable : (p.specTable || {})
        };
    }

    function renderShopAll() {
        renderShopHeaderCounts();
        renderShopCatalog();
        renderShopCart();
        renderShopOrders();
    }

    function renderShopHeaderCounts() {
        document.getElementById("cart-count").textContent = state.shop.cart.itemCount || 0;
        document.getElementById("cart-total").textContent = Number(state.shop.cart.total || 0).toFixed(2);
        document.getElementById("orders-count").textContent = (state.shop.orders || []).length;
        document.getElementById("compare-count").textContent = state.shop.selectedCompare.size;
        updateShopMobileIndicators();

        const banner = document.getElementById("highlight-banner");
        if (state.shop.highlightedSkus && state.shop.highlightedSkus.length) {
            banner.textContent = t("copilotPickPrefix") + (state.shop.highlightReason || state.shop.highlightedSkus.join(", "));
            banner.classList.remove("hidden");
        } else {
            banner.classList.add("hidden");
        }
    }

    function renderShopCatalog() {
        const grid = document.getElementById("shop-catalog-grid");
        const q = state.shop.search.trim().toLowerCase();
        const cat = state.shop.category;
        const highlightedSet = new Set(state.shop.highlightedSkus || []);

        const filtered = state.shop.catalog
            .filter(p => cat === "All" || p.category === cat)
            .filter(p => {
                if (!q) return true;
                const loc = localizedProduct(p);
                return p.title.toLowerCase().includes(q)
                        || p.sku.toLowerCase().includes(q)
                        || p.description.toLowerCase().includes(q)
                        || (p.brandLine || "").toLowerCase().includes(q)
                        || loc.title.toLowerCase().includes(q)
                        || loc.desc.toLowerCase().includes(q);
            });

        grid.innerHTML = filtered.map(p => {
            const loc = localizedProduct(p);
            const isPicked = highlightedSet.has(p.sku);
            const checked = state.shop.selectedCompare.has(p.sku) ? "checked" : "";
            const hasDiscount = Number(p.originalPrice || 0) > Number(p.price || 0);
            const savings = hasDiscount ? Math.round(Number(p.originalPrice) - Number(p.price)) : 0;
            const isLowStock = Number(p.stock) <= 7;
            const colors = p.colors || [];

            return `
                <article class="product-card ${isPicked ? "highlighted" : ""}">
                    <div class="product-img-wrap" data-open-pdp="${esc(p.sku)}">
                        <img src="${esc(p.imageUrl)}" alt="${esc(loc.title)}" loading="lazy" />
                        <div class="product-badge-stack">
                            ${isPicked ? `<span class="copilot-pick-badge">${esc(t("copilotPick"))}</span>` : ""}
                            ${loc.badge ? `<span class="merch-badge">${esc(loc.badge)}</span>` : ""}
                            ${hasDiscount ? `<span class="savings-badge">${esc(t("savePrefix"))}${savings}</span>` : ""}
                        </div>
                        <label class="compare-pill-float" onclick="event.stopPropagation()">
                            <input type="checkbox" data-compare-sku="${esc(p.sku)}" ${checked} />
                            <span>${esc(t("compareCheckLabel"))}</span>
                        </label>
                    </div>
                    <div class="product-card-body">
                        <div class="product-brand-row">
                            <span class="product-brand-line">${esc(loc.brandLine)}</span>
                            <span class="product-cat-tag">${esc(loc.category)}</span>
                        </div>
                        <div class="product-title" data-open-pdp="${esc(p.sku)}">${esc(loc.title)}</div>
                        <div class="product-rating-row">
                            <span class="stars-visual">${starsHtml(p.rating)}</span>
                            <span class="rating-num">${p.rating.toFixed(1)}</span>
                            <span class="rating-count">(${p.reviewCount})</span>
                        </div>
                        ${colors.length ? `
                            <div class="product-swatches">
                                ${colors.slice(0, 4).map(c => `<span class="swatch-dot" title="${esc(c)}" style="background:${colorToCss(c)};"></span>`).join("")}
                                <span class="swatch-label">${esc(colors[0])}</span>
                            </div>
                        ` : ""}
                        <div class="product-desc">${esc(loc.desc)}</div>
                        <div class="product-price-stock">
                            <div class="price-group">
                                <span class="product-price">$${p.price.toFixed(2)}</span>
                                ${hasDiscount ? `<span class="product-orig-price">$${Number(p.originalPrice).toFixed(2)}</span>` : ""}
                            </div>
                            <span class="stock-pill ${isLowStock ? "stock-low" : "stock-ok"}">
                                ${isLowStock ? esc(t("onlyLeftInStock")(p.stock)) : esc(t("inStockShipsToday"))}
                            </span>
                        </div>
                        <div class="product-actions">
                            <button class="btn btn-primary btn-sm" data-add-sku="${esc(p.sku)}" type="button">${esc(t("btnAddToCart"))}</button>
                            <button class="btn btn-secondary btn-sm" data-open-pdp="${esc(p.sku)}" type="button">${esc(t("btnDetails"))}</button>
                            <button class="btn btn-ghost btn-sm btn-ask-sm" data-ask-sku="${esc(p.sku)}" type="button" title="${esc(t("btnAskCopilot"))}">✨ ${esc(t("btnAskCopilot"))}</button>
                        </div>
                    </div>
                </article>
            `;
        }).join("");

        grid.querySelectorAll("[data-open-pdp]").forEach(el => {
            el.addEventListener("click", () => openProductDetailModal(el.dataset.openPdp));
        });
        grid.querySelectorAll("[data-add-sku]").forEach(btn => {
            btn.addEventListener("click", async () => {
                const origText = btn.textContent;
                const snap = await postJson("/shop/api/cart/add", { sku: btn.dataset.addSku, quantity: 1 });
                applyShopSnapshot(snap);
                const freshBtn = grid.querySelector(`[data-add-sku="${CSS.escape(btn.dataset.addSku)}"]`);
                if (freshBtn) {
                    freshBtn.textContent = t("pdpAddedFeedback");
                    freshBtn.classList.remove("btn-primary");
                    freshBtn.classList.add("btn-success");
                    setTimeout(() => {
                        freshBtn.textContent = origText;
                        freshBtn.classList.remove("btn-success");
                        freshBtn.classList.add("btn-primary");
                    }, 900);
                }
            });
        });
        grid.querySelectorAll("[data-ask-sku]").forEach(btn => {
            btn.addEventListener("click", () => {
                const prod = state.shop.catalog.find(item => item.sku === btn.dataset.askSku);
                if (!prod) return;
                const loc = localizedProduct(prod);
                const prompt = t("shopAskProductPrompt")(loc.title, prod.sku);
                if (isMobileViewport()) setShopMobilePane("copilot");
                if (state.shop.running) {
                    const input = document.getElementById("shop-chat-input");
                    if (input) {
                        input.value = prompt;
                        input.focus();
                    }
                } else {
                    sendShopMessage(prompt);
                }
            });
        });
        grid.querySelectorAll("[data-compare-sku]").forEach(cb => {
            cb.addEventListener("change", () => {
                const sku = cb.dataset.compareSku;
                if (cb.checked) state.shop.selectedCompare.add(sku);
                else state.shop.selectedCompare.delete(sku);
                renderShopHeaderCounts();
            });
        });
    }

    function renderShopCart() {
        const container = document.getElementById("shop-cart-items");
        const summary = document.getElementById("shop-cart-summary");
        const items = state.shop.cart.items || [];
        if (!items.length) {
            container.innerHTML = `<div class="muted-text">${esc(t("cartEmpty"))}</div>`;
            summary.classList.add("hidden");
            return;
        }
        container.innerHTML = items.map(it => {
            const catItem = state.shop.catalog.find(c => c.sku === it.sku);
            const locTitle = catItem ? localizedProduct(catItem).title : it.title;
            const img = it.imageUrl || (catItem && catItem.imageUrl) || "";
            return `
                <div class="cart-row">
                    <div class="cart-item-left">
                        ${img ? `<img class="cart-thumb" src="${esc(img)}" alt="${esc(locTitle)}" />` : ""}
                        <div class="cart-item-info">
                            <div class="cart-item-title">${esc(locTitle)}</div>
                            <div class="muted-text"><code>${esc(it.sku)}</code> · $${Number(it.price).toFixed(2)}</div>
                        </div>
                    </div>
                    <div class="cart-item-right">
                        <div class="qty-stepper">
                            <button class="qty-stepper-btn" data-qty-sku="${esc(it.sku)}" data-next-qty="${it.quantity - 1}" type="button">−</button>
                            <span class="qty-stepper-val">${it.quantity}</span>
                            <button class="qty-stepper-btn" data-qty-sku="${esc(it.sku)}" data-next-qty="${it.quantity + 1}" type="button">+</button>
                        </div>
                        <span class="cart-line-subtotal">$${Number(it.subtotal).toFixed(2)}</span>
                        <button class="btn btn-ghost btn-xs" data-remove-sku="${esc(it.sku)}" type="button">${esc(t("btnRemove"))}</button>
                    </div>
                </div>
            `;
        }).join("");

        summary.classList.remove("hidden");
        const total = Number(state.shop.cart.total || 0).toFixed(2);
        summary.innerHTML = `
            <div class="cart-summary-row">
                <span class="muted-text">${esc(t("subtotalLabel"))}</span>
                <span>$${total}</span>
            </div>
            <div class="cart-summary-row">
                <span class="muted-text">${esc(t("shippingLabel"))}</span>
                <span style="color:var(--success); font-weight:700;">${esc(t("freeShippingVal"))}</span>
            </div>
            <div class="cart-summary-row cart-summary-total">
                <span>${esc(t("estimatedTotalLabel"))}</span>
                <span>$${total}</span>
            </div>
        `;

        container.querySelectorAll("[data-qty-sku]").forEach(btn => {
            btn.addEventListener("click", async () => {
                try {
                    const snap = await postJson("/shop/api/cart/qty", {
                        sku: btn.dataset.qtySku,
                        quantity: Number(btn.dataset.nextQty)
                    });
                    applyShopSnapshot(snap);
                } catch (_) {}
            });
        });
        container.querySelectorAll("[data-remove-sku]").forEach(btn => {
            btn.addEventListener("click", async () => {
                const snap = await postJson("/shop/api/cart/remove", { sku: btn.dataset.removeSku });
                applyShopSnapshot(snap);
            });
        });
    }

    function renderShopOrders() {
        const list = document.getElementById("shop-orders-list");
        const orders = state.shop.orders || [];
        if (!orders.length) {
            list.innerHTML = `<div class="muted-text">${esc(t("ordersEmpty"))}</div>`;
            return;
        }
        list.innerHTML = orders.map(o => `
            <div class="order-card">
                <div class="order-card-head">
                    <div>
                        <strong>${esc(o.orderId)}</strong>
                        <span class="tag tag-success">${esc(o.status)}</span>
                    </div>
                    <strong>$${Number(o.total).toFixed(2)}</strong>
                </div>
                <div class="order-timeline">
                    <span class="order-step-done">${esc(t("orderPlacedStep"))}</span>
                    <span>→</span>
                    <span class="order-step-active">${esc(t("preparingDispatchStep"))}</span>
                    <span>→</span>
                    <span>${esc(t("expressDeliveryStep"))}</span>
                </div>
                <div class="order-item-pills">
                    ${(o.items || []).map(i => {
                        const catItem = state.shop.catalog.find(c => c.sku === i.sku);
                        const img = i.imageUrl || (catItem && catItem.imageUrl) || "";
                        const title = catItem ? localizedProduct(catItem).title : i.title;
                        return `
                            <span class="order-item-pill">
                                ${img ? `<img src="${esc(img)}" alt="${esc(title)}" />` : ""}
                                <span>${i.quantity}× ${esc(title)}</span>
                            </span>
                        `;
                    }).join("")}
                </div>
                ${o.shippingAddress ? `<div class="muted-text">${esc(t("shipToLabel"))} ${esc(o.shippingAddress)}</div>` : ""}
            </div>
        `).join("");
    }

    async function runStructuredComparison() {
        const skus = Array.from(state.shop.selectedCompare);
        const panel = document.getElementById("shop-comparison-panel");
        const body = document.getElementById("shop-comparison-body");
        panel.classList.remove("hidden");
        body.innerHTML = `<div class="muted-text">${esc(t("runningCompare"))}</div>`;
        panel.scrollIntoView({ behavior: "smooth", block: "nearest" });
        try {
            const res = await postJson("/shop/api/compare", { skus });
            const c = res.comparison;
            body.innerHTML = `
                <p class="muted-text" style="margin:4px 0 8px;">${esc(c.summary)}</p>
                <div class="comparison-table-wrap">
                    <table class="compare-table">
                        <thead>
                            <tr>
                                <th>${esc(t("thProduct"))}</th>
                                <th>${esc(t("thSku"))}</th>
                                <th>${esc(t("thPrice"))}</th>
                                <th>${esc(t("thRating"))}</th>
                                <th>${esc(t("thStrength"))}</th>
                                <th>${esc(t("thTradeoff"))}</th>
                            </tr>
                        </thead>
                        <tbody>
                            ${(c.rows || []).map(r => {
                                const prod = state.shop.catalog.find(item => item.sku === r.sku);
                                const img = prod ? prod.imageUrl : "";
                                return `
                                    <tr>
                                        <td>
                                            <div class="compare-prod-cell">
                                                ${img ? `<img src="${esc(img)}" alt="${esc(r.title)}" />` : ""}
                                                <button class="compare-prod-link" data-cmp-pdp="${esc(r.sku)}" type="button">${esc(r.title)}</button>
                                            </div>
                                        </td>
                                        <td><code>${esc(r.sku)}</code></td>
                                        <td><strong>$${Number(r.price).toFixed(2)}</strong></td>
                                        <td>⭐ ${Number(r.rating).toFixed(1)}</td>
                                        <td>${esc(r.keyStrength)}</td>
                                        <td>${esc(r.tradeoff)}</td>
                                    </tr>
                                `;
                            }).join("")}
                        </tbody>
                    </table>
                </div>
                <div class="winner-box">
                    <strong>${esc(t("winnerLabel"))}: ${esc(c.winnerSku)}</strong> — ${esc(c.winnerReason)}
                </div>
            `;
            body.querySelectorAll("[data-cmp-pdp]").forEach(btn => {
                btn.addEventListener("click", () => openProductDetailModal(btn.dataset.cmpPdp));
            });
        } catch (err) {
            body.innerHTML = `<div class="tag tag-danger">${esc(err.message)}</div>`;
        }
    }

    async function sendShopMessage(text) {
        const streamEl = document.getElementById("shop-chat-stream");
        appendMessageBubble(streamEl, "user", text);
        const assistantCtx = createAssistantTurnBlock(streamEl, {
            enableCitations: false,
            enableRufusCards: true
        });

        state.shop.running = true;
        updateShopMobileIndicators();
        document.getElementById("shop-steer-bar").classList.remove("hidden");

        try {
            await streamAgUiRun("/shop/agui/run", {
                threadId: state.shop.threadId,
                messages: [{ role: "user", content: text }]
            }, {}, ev => handleShopAgUiEvent(ev, assistantCtx));
            await loadShopState();
        } catch (err) {
            assistantCtx.appendText("\n\n" + t("errorPrefix") + err.message);
        } finally {
            state.shop.running = false;
            updateShopMobileIndicators();
            document.getElementById("shop-steer-bar").classList.add("hidden");
        }
    }

    function handleShopAgUiEvent(ev, ctx) {
        switch (ev.type) {
            case "TEXT_MESSAGE_START":
                ctx.separateMessageSegment();
                break;
            case "TEXT_MESSAGE_CONTENT":
                ctx.appendText(ev.delta || "");
                break;
            case "TOOL_CALL_START":
                ctx.addToolChip(ev.toolCallId, ev.toolCallName);
                break;
            case "TOOL_CALL_RESULT":
                ctx.finishToolChip(ev.toolCallId, ev.metadata && ev.metadata.isError);
                break;
            case "STATE_DELTA":
                applyShopStateDelta(ev.delta);
                break;
            case "STATE_SNAPSHOT":
                if (ev.snapshot && ev.snapshot.storefront) {
                    applyShopSnapshot(ev.snapshot.storefront);
                }
                break;
            case "RUN_ERROR":
                ctx.appendText("\n\n" + t("errorPrefix") + (ev.message || "Run failed"));
                break;
            case "CUSTOM":
                if (ev.name === "openhusky:tool_progress" && ev.value) {
                    ctx.setProgress(ev.value.message || "");
                } else if (ev.name === "openhusky:steering_applied" && ev.value) {
                    ctx.addNote(t("steeredNotePrefix") + "\"" + ev.value.steeringText + "\"");
                } else if (ev.name === "openhusky:approval_requested" && ev.value) {
                    state.shop.pendingApprovalCount += 1;
                    updateShopMobileIndicators();
                    showShopMobileJumpBanner(t("jumpToCopilotApproval"));
                    ctx.renderHitlCard(ev.value, async (decision) => {
                        await postJson("/shop/agui/approve", {
                            approvalId: ev.value.approvalId,
                            decision
                        });
                    });
                } else if (ev.name === "openhusky:approval_resolved" && ev.value) {
                    state.shop.pendingApprovalCount = Math.max(0, state.shop.pendingApprovalCount - 1);
                    updateShopMobileIndicators();
                    if (state.shop.pendingApprovalCount === 0) {
                        const jumpBanner = document.getElementById("shop-mobile-jump-banner");
                        if (jumpBanner) jumpBanner.classList.add("hidden");
                    }
                    ctx.markApprovalResolved(ev.value.approvalId, ev.value.approved);
                }
                break;
            default:
                break;
        }
    }

    async function steerShopRun(instruction) {
        await postJson("/shop/agui/steer", {
            threadId: state.shop.threadId,
            instruction
        });
    }

    // ==================== DEMO 2: ENTERPRISE SUPPORT WORKSPACE ====================
    function bindSupportEvents() {
        document.getElementById("support-customer-select").addEventListener("change", e => {
            state.support.activeCustomerId = e.target.value;
            const brand = activeSupportBrand();
            if (brand && brand.tickets) {
                const matchTicket = brand.tickets.find(tk => tk.customerId === state.support.activeCustomerId);
                if (matchTicket) state.support.activeTicketIdByTenant[brand.tenantId] = matchTicket.ticketId;
            }
            renderSupportHeader();
            renderSupportTicketInbox(brand);
            renderSupportTicketContext();
            renderSupportCustomerCrm();
            loadSupportMemory();
        });

        document.getElementById("btn-support-new-session").addEventListener("click", () => {
            const tenantId = state.support.activeTenantId;
            state.support.threadsByTenant[tenantId] = "sup-" + tenantId + "-" + cryptoRandom();
            renderSupportHeader();
            renderSupportChatHistory();
        });

        document.getElementById("btn-probe-403").addEventListener("click", runCrossTenantProbe);

        document.getElementById("support-chat-form").addEventListener("submit", e => {
            e.preventDefault();
            const input = document.getElementById("support-chat-input");
            const text = input.value.trim();
            if (!text || state.support.running) return;
            input.value = "";
            sendSupportMessage(text);
        });

        document.getElementById("btn-support-abort").addEventListener("click", () => {
            const threadId = activeSupportThreadId();
            postJson("/support/agui/abort", { threadId, reason: "Agent run stopped" }, supportAuthHeaders()).catch(() => {});
        });

        document.querySelectorAll(".left-rail-tab").forEach(tab => {
            tab.addEventListener("click", () => setSupportLeftTab(tab.dataset.leftTab));
        });

        document.querySelectorAll(".ops-tab").forEach(tab => {
            tab.addEventListener("click", () => setSupportOpsTab(tab.dataset.ops));
        });

        document.querySelectorAll("#support-mobile-pane-bar .mobile-pane-tab").forEach(btn => {
            btn.addEventListener("click", () => setSupportMobilePane(btn.dataset.supportPane));
        });

        document.getElementById("support-approval-status-pill").addEventListener("click", () => {
            setSupportMobilePane("ops");
            setSupportOpsTab("approvals");
        });

        document.getElementById("btn-run-triage").addEventListener("click", runSupportTriage);
        document.getElementById("btn-refresh-approvals").addEventListener("click", loadSupportApprovals);
        document.getElementById("btn-refresh-memory").addEventListener("click", loadSupportMemory);
        document.getElementById("btn-refresh-traces").addEventListener("click", loadSupportTraces);
    }

    function setSupportLeftTab(tabName) {
        const active = tabName === "kb" ? "kb" : "inbox";
        state.support.leftTab = active;
        document.querySelectorAll(".left-rail-tab").forEach(btn => {
            const on = btn.dataset.leftTab === active;
            btn.classList.toggle("active", on);
            btn.setAttribute("aria-selected", on ? "true" : "false");
        });
        document.getElementById("support-inbox-pane").classList.toggle("active", active === "inbox");
        document.getElementById("support-kb-pane").classList.toggle("active", active === "kb");
    }

    function setSupportMobilePane(pane) {
        const activePane = (pane === "ops" || pane === "kb") ? pane : "chat";
        state.support.mobilePane = activePane;
        document.querySelectorAll("#support-mobile-pane-bar .mobile-pane-tab").forEach(btn => {
            const isActive = btn.dataset.supportPane === activePane;
            btn.classList.toggle("active", isActive);
            btn.setAttribute("aria-selected", isActive ? "true" : "false");
        });
        const chatEl = document.querySelector(".support-chat-col");
        const opsEl = document.querySelector(".support-ops-col");
        const kbEl = document.querySelector(".support-kb-col");
        if (chatEl) chatEl.classList.toggle("mobile-pane-active", activePane === "chat");
        if (opsEl) opsEl.classList.toggle("mobile-pane-active", activePane === "ops");
        if (kbEl) kbEl.classList.toggle("mobile-pane-active", activePane === "kb");

        if (activePane === "chat") {
            requestAnimationFrame(() => {
                const stream = document.getElementById("support-chat-stream");
                if (stream) stream.scrollTop = stream.scrollHeight;
            });
        }
    }

    function setSupportOpsTab(opsTab) {
        state.support.activeOpsTab = opsTab;
        document.querySelectorAll(".ops-tab").forEach(tab => {
            tab.classList.toggle("active", tab.dataset.ops === opsTab);
        });
        document.querySelectorAll(".ops-pane").forEach(pane => {
            pane.classList.toggle("active", pane.id === "ops-pane-" + opsTab);
        });
    }

    function localizedBrand(brand) {
        if (!brand) return null;
        if (state.lang !== "zh") return brand;
        const zh = TENANT_ZH_META[brand.tenantId];
        if (!zh) return brand;
        return Object.assign({}, brand, {
            displayName: zh.displayName,
            industry: zh.industry,
            quickPrompts: zh.quickPrompts
        });
    }

    async function loadSupportTenants() {
        const res = await fetch("/support/api/tenants");
        const data = await res.json();
        state.support.tenants = data.tenants || [];
        for (const tnt of state.support.tenants) {
            if (!state.support.threadsByTenant[tnt.tenantId]) {
                state.support.threadsByTenant[tnt.tenantId] = "sup-" + tnt.tenantId + "-" + cryptoRandom();
            }
            if (tnt.orders) {
                state.support.ordersByTenant[tnt.tenantId] = tnt.orders;
            }
            if (!state.support.activeTicketIdByTenant[tnt.tenantId] && tnt.tickets && tnt.tickets.length) {
                state.support.activeTicketIdByTenant[tnt.tenantId] = tnt.tickets[0].ticketId;
            }
        }
        renderSupportTenantButtons();
    }

    function renderSupportTenantButtons() {
        const switcher = document.getElementById("support-tenant-switcher");
        if (!state.support.tenants.length) return;
        switcher.innerHTML = state.support.tenants.map(raw => {
            const b = localizedBrand(raw);
            return `
                <button class="tenant-btn ${b.tenantId === state.support.activeTenantId ? "active" : ""}"
                        data-tenant="${esc(b.tenantId)}" type="button">${esc(b.displayName)}</button>
            `;
        }).join("");
        switcher.querySelectorAll(".tenant-btn").forEach(btn => {
            btn.addEventListener("click", () => switchSupportTenant(btn.dataset.tenant));
        });
    }

    function switchSupportTenant(tenantId) {
        state.support.activeTenantId = tenantId;
        const brand = activeSupportBrand();
        if (brand && brand.customers && brand.customers.length) {
            state.support.activeCustomerId = brand.customers[0].customerId;
        }
        document.querySelectorAll("#support-tenant-switcher .tenant-btn")
                .forEach(b => b.classList.toggle("active", b.dataset.tenant === tenantId));
        renderSupportAll();
        refreshSupportOps();
    }

    function activeSupportBrand() {
        const raw = state.support.tenants.find(t => t.tenantId === state.support.activeTenantId);
        return localizedBrand(raw);
    }

    function activeSupportCustomer(brand) {
        const b = brand || activeSupportBrand();
        if (!b || !b.customers) return null;
        return b.customers.find(c => c.customerId === state.support.activeCustomerId) || b.customers[0] || null;
    }

    function activeSupportTicket(brand) {
        const b = brand || activeSupportBrand();
        if (!b || !b.tickets || !b.tickets.length) return null;
        const activeId = state.support.activeTicketIdByTenant[b.tenantId];
        return b.tickets.find(tk => tk.ticketId === activeId) || b.tickets[0];
    }

    function activeSupportOrders(tenantId) {
        const tid = tenantId || state.support.activeTenantId;
        if (state.support.ordersByTenant[tid]) return state.support.ordersByTenant[tid];
        const raw = state.support.tenants.find(t => t.tenantId === tid);
        return (raw && raw.orders) || [];
    }

    function activeSupportThreadId() {
        const tid = state.support.activeTenantId;
        if (!state.support.threadsByTenant[tid]) {
            state.support.threadsByTenant[tid] = "sup-" + tid + "-" + cryptoRandom();
        }
        return state.support.threadsByTenant[tid];
    }

    function supportAuthHeaders(tenantOverride, userOverride) {
        const tid = tenantOverride || state.support.activeTenantId;
        const uid = userOverride || state.support.activeCustomerId;
        return { "Authorization": "Bearer " + tid + ":" + uid };
    }

    function renderSupportAll() {
        const brand = activeSupportBrand();
        if (!brand) return;

        const demoEl = document.getElementById("demo-support");
        if (demoEl) demoEl.dataset.tenant = brand.tenantId;

        const custSel = document.getElementById("support-customer-select");
        custSel.innerHTML = (brand.customers || []).map(c => `
            <option value="${esc(c.customerId)}" ${c.customerId === state.support.activeCustomerId ? "selected" : ""}>
                ${esc(c.name)} (${esc(c.tier)})
            </option>
        `).join("");

        renderSupportHeader();
        renderSupportTicketInbox(brand);
        renderSupportKb(brand);
        renderSupportTicketContext();
        renderSupportChips(brand);
        renderSupportChatHistory();
        renderSupportCustomerCrm();
    }

    function renderSupportHeader() {
        const brand = activeSupportBrand();
        document.getElementById("support-thread-pill").textContent = t("threadPrefix") + activeSupportThreadId();
        if (brand) {
            const code = brand.tenantId === "trail-peak" ? "TP" : "NC";
            document.getElementById("support-brand-emblem").textContent = code;
            document.getElementById("support-fin-avatar").textContent = code;
            document.getElementById("support-tenant-domain").textContent = brand.domain || "";
            document.getElementById("crm-tenant-pill").textContent = code + " CRM";
            document.getElementById("support-chat-title").textContent = brand.displayName + t("deskSuffix");
            document.getElementById("support-chat-subtitle").textContent =
                    brand.industry + " · " + (brand.supportEmail || ("Bearer " + brand.tenantId + ":" + state.support.activeCustomerId));
        }
    }

    function renderSupportTicketInbox(brand) {
        const b = brand || activeSupportBrand();
        const list = document.getElementById("support-ticket-list");
        const countBadge = document.getElementById("inbox-count-badge");
        if (!b || !list) return;
        const tickets = b.tickets || [];
        if (countBadge) countBadge.textContent = tickets.length;
        const activeTicket = activeSupportTicket(b);
        const orders = activeSupportOrders(b.tenantId);

        list.innerHTML = tickets.map(tk => {
            const cust = (b.customers || []).find(c => c.customerId === tk.customerId);
            const isSelected = activeTicket && tk.ticketId === activeTicket.ticketId;
            const subj = state.lang === "zh" && tk.subjectZh ? tk.subjectZh : tk.subject;
            const linkedOrder = orders.find(o => o.id === tk.orderOrInvoiceId);
            const effStatus = (linkedOrder && (linkedOrder.status === "REFUNDED" || linkedOrder.status === "CREDITED"))
                ? "RESOLVED" : tk.status;
            const prioClass = tk.priority === "P1" ? "priority-p1" : (tk.priority === "P2" ? "priority-p2" : "priority-p3");
            return `
                <button class="ticket-card ${isSelected ? "active" : ""}" data-ticket-id="${esc(tk.ticketId)}" type="button">
                    <div class="ticket-card-top">
                        <span class="ticket-id-group">
                            <span class="priority-pill ${prioClass}">${esc(tk.priority)}</span>
                            <span>#${esc(tk.ticketId)}</span>
                        </span>
                        <span class="muted-text" style="font-size:11px;">${esc(tk.elapsed)}</span>
                    </div>
                    <div class="ticket-subject">${esc(subj)}</div>
                    <div class="ticket-card-meta">
                        <span class="channel-pill">${esc(tk.channel)}</span>
                        <span class="tag ${statusTagClass(effStatus)}">${esc(translateStatus(effStatus))}</span>
                    </div>
                    <div class="ticket-card-meta">
                        <span>${esc(cust ? cust.name : tk.customerId)}</span>
                        <code>${esc(tk.orderOrInvoiceId)}</code>
                    </div>
                </button>
            `;
        }).join("");

        list.querySelectorAll("[data-ticket-id]").forEach(btn => {
            btn.addEventListener("click", () => {
                const tk = tickets.find(item => item.ticketId === btn.dataset.ticketId);
                if (!tk) return;
                state.support.activeTicketIdByTenant[b.tenantId] = tk.ticketId;
                if (tk.customerId) {
                    state.support.activeCustomerId = tk.customerId;
                    const sel = document.getElementById("support-customer-select");
                    if (sel) sel.value = tk.customerId;
                }
                renderSupportHeader();
                renderSupportTicketInbox(b);
                renderSupportTicketContext();
                renderSupportCustomerCrm();
                loadSupportMemory();
                if (isMobileViewport()) setSupportMobilePane("chat");
            });
        });
    }

    function renderSupportTicketContext() {
        const strip = document.getElementById("support-ticket-context");
        const brand = activeSupportBrand();
        const tk = activeSupportTicket(brand);
        if (!strip || !brand || !tk) {
            if (strip) strip.classList.add("hidden");
            return;
        }
        strip.classList.remove("hidden");
        const cust = activeSupportCustomer(brand);
        const orders = activeSupportOrders(brand.tenantId);
        const linkedOrder = orders.find(o => o.id === tk.orderOrInvoiceId);
        const pendingCount = state.support.pendingApprovalsCountByTenant[brand.tenantId] || 0;
        let effStatus = tk.status;
        if (pendingCount > 0) effStatus = "AWAITING SUPERVISOR";
        else if (linkedOrder && (linkedOrder.status === "REFUNDED" || linkedOrder.status === "CREDITED")) effStatus = "RESOLVED";

        const subj = state.lang === "zh" && tk.subjectZh ? tk.subjectZh : tk.subject;
        const promptText = state.lang === "zh" && tk.promptZh ? tk.promptZh : tk.prompt;
        const prioClass = tk.priority === "P1" ? "priority-p1" : (tk.priority === "P2" ? "priority-p2" : "priority-p3");

        strip.innerHTML = `
            <div class="ticket-context-info">
                <span class="priority-pill ${prioClass}">${esc(tk.priority)}</span>
                <code>#${esc(tk.ticketId)}</code>
                <span class="ticket-context-subject">${esc(subj)}</span>
                <span class="channel-pill">${esc(tk.channel)}</span>
                <span class="tag ${statusTagClass(effStatus)}">${esc(translateStatus(effStatus))}</span>
                ${cust && cust.slaTarget ? `<span class="muted-text">SLA: ${esc(cust.slaTarget)}</span>` : ""}
                <code>${esc(tk.orderOrInvoiceId)}</code>
            </div>
            <button id="btn-simulate-ticket-inquiry" class="btn btn-primary btn-xs" type="button">${esc(t("btnSimulateInquiry"))}</button>
        `;

        const simBtn = document.getElementById("btn-simulate-ticket-inquiry");
        if (simBtn) {
            simBtn.addEventListener("click", () => {
                if (!state.support.running && promptText) {
                    sendSupportMessage(promptText);
                }
            });
        }
    }

    function renderSupportKb(brand) {
        const viewer = document.getElementById("support-kb-viewer");
        const skillsHtml = (brand.skills || []).map(sk => {
            const resourcesHtml = Object.entries(sk.resources || {}).map(([path, content]) => `
                <div class="kb-card ${isCitationActive(path) ? "active-citation" : ""}" data-kb-key="${esc(path)}">
                    <div class="kb-card-title">📄 ${esc(sk.name)} / ${esc(path)}</div>
                    ${renderMarkdownSafe(content, false)}
                </div>
            `).join("");
            return `
                <div class="kb-card ${isCitationActive(sk.name) ? "active-citation" : ""}" data-kb-key="${esc(sk.name)}">
                    <div class="kb-card-title">📘 ${esc(t("skillPrefix"))}${esc(sk.name)}</div>
                    <div class="muted-text">${esc(sk.description)}</div>
                    ${renderMarkdownSafe(sk.body, false)}
                </div>
                ${resourcesHtml}
            `;
        }).join("");

        const kbHtml = (brand.kbArticles || []).map(a => `
            <div class="kb-card ${isCitationActive(a.id) ? "active-citation" : ""}" data-kb-key="${esc(a.id)}">
                <div class="kb-card-title">🔖 ${esc(a.id)}: ${esc(a.title)}</div>
                <div class="muted-text">${esc(a.summary)}</div>
            </div>
        `).join("");

        viewer.innerHTML = skillsHtml + kbHtml;
    }

    function isCitationActive(key) {
        return state.support.activeCitation && state.support.activeCitation.includes(key);
    }

    function highlightCitation(citeText) {
        state.support.activeCitation = citeText;
        setSupportLeftTab("kb");
        if (isMobileViewport()) {
            setSupportMobilePane("kb");
        }
        const brand = activeSupportBrand();
        if (brand) renderSupportKb(brand);
        requestAnimationFrame(() => {
            const match = document.querySelector("#support-kb-viewer .kb-card.active-citation");
            if (match) match.scrollIntoView({ behavior: "smooth", block: "nearest" });
        });
    }

    function renderSupportChips(brand) {
        const chips = document.getElementById("support-quick-chips");
        chips.innerHTML = (brand.quickPrompts || []).map(p => `
            <button class="chip-btn" type="button" data-sup-prompt="${esc(p)}">${esc(p)}</button>
        `).join("");
        chips.querySelectorAll("[data-sup-prompt]").forEach(btn => {
            btn.addEventListener("click", () => {
                if (!state.support.running) sendSupportMessage(btn.dataset.supPrompt);
            });
        });
    }

    function renderSupportCustomerCrm() {
        const view = document.getElementById("support-customer-crm-view");
        const brand = activeSupportBrand();
        const cust = activeSupportCustomer(brand);
        if (!view || !brand || !cust) return;

        const orders = activeSupportOrders(brand.tenantId).slice().sort((a, b) => {
            const aMine = a.customerId === cust.customerId ? 0 : 1;
            const bMine = b.customerId === cust.customerId ? 0 : 1;
            return aMine - bMine;
        });

        const ordersHtml = orders.length
            ? orders.map(o => {
                const owner = (brand.customers || []).find(c => c.customerId === o.customerId);
                return `
                    <div class="crm-order-card">
                        <div class="crm-order-top">
                            ${o.imageUrl
                                ? `<img class="crm-order-thumb" src="${esc(o.imageUrl)}" alt="${esc(o.item)}" />`
                                : `<span class="crm-invoice-badge">${esc(o.id)}</span>`}
                            <div class="crm-order-info">
                                <div class="crm-order-id-row">
                                    <code>${esc(o.id)}</code>
                                    <span class="tag ${statusTagClass(o.status)}">${esc(translateStatus(o.status))}</span>
                                </div>
                                <div class="crm-order-item">${esc(o.item)}</div>
                                <div class="muted-text" style="font-size:11.5px; margin-top:2px;">${esc(o.notes)}</div>
                            </div>
                        </div>
                        <div class="crm-order-foot">
                            <span>${esc(owner ? owner.name : o.customerId)} · ${esc(o.referenceCode || o.date)}</span>
                            <strong style="color:var(--text);">$${Number(o.amount).toFixed(2)}</strong>
                        </div>
                    </div>
                `;
            }).join("")
            : `<div class="muted-text">${esc(t("crmNoOrders"))}</div>`;

        view.innerHTML = `
            <div class="crm-profile-card">
                <div class="crm-head">
                    <span class="crm-avatar" style="background:${esc(cust.avatarColor || brand.accentColor || "#2563eb")};">${esc(initialsOf(cust.name))}</span>
                    <div style="min-width:0;">
                        <div class="crm-name-row">
                            <span class="crm-name">${esc(cust.name)}</span>
                            <span class="tag tag-info">${esc(cust.tier)}</span>
                        </div>
                        <div class="muted-text">${esc(cust.email)}</div>
                    </div>
                </div>
                <div class="crm-meta-grid">
                    <div>
                        <div class="crm-kv-label">${esc(t("crmCompanyLabel"))}</div>
                        <div class="crm-kv-val">${esc(cust.company || brand.displayName)}</div>
                    </div>
                    <div>
                        <div class="crm-kv-label">${esc(t("crmRoleLabel"))}</div>
                        <div class="crm-kv-val">${esc(cust.role || cust.tier)}</div>
                    </div>
                    <div>
                        <div class="crm-kv-label">${esc(t("crmLocationLabel"))}</div>
                        <div class="crm-kv-val">${esc(cust.location || "—")}</div>
                    </div>
                    <div>
                        <div class="crm-kv-label">${esc(t("crmLtvLabel"))}</div>
                        <div class="crm-kv-val">${esc(cust.ltv || "—")}</div>
                    </div>
                    <div>
                        <div class="crm-kv-label">${esc(t("crmSlaLabel"))}</div>
                        <div class="crm-kv-val">${esc(cust.slaTarget || "Standard")}</div>
                    </div>
                    <div>
                        <div class="crm-kv-label">${esc(t("crmMemberSinceLabel"))}</div>
                        <div class="crm-kv-val">${esc(cust.memberSince || "—")}</div>
                    </div>
                </div>
            </div>

            <div class="crm-orders-title">${esc(t("crmActiveOrdersTitle"))}</div>
            ${ordersHtml}
        `;
    }

    function renderSupportChatHistory() {
        const streamEl = document.getElementById("support-chat-stream");
        streamEl.innerHTML = "";
        const threadId = activeSupportThreadId();
        const saved = state.support.chatsByThread[threadId] || [];
        const brand = activeSupportBrand();
        for (const item of saved) {
            if (item.role === "user") {
                appendMessageBubble(streamEl, "user", item.text, item.senderMeta);
            } else {
                const ctx = createAssistantTurnBlock(streamEl, {
                    enableCitations: true,
                    enableRufusCards: false,
                    senderMeta: item.senderMeta || supportAssistantMeta(brand),
                    timestamp: item.timestamp
                });
                for (const tool of item.tools || []) {
                    ctx.addToolChip(tool.id, tool.name);
                    ctx.finishToolChip(tool.id, tool.isError);
                }
                ctx.setHtmlWithCitations(item.text);
            }
        }
    }

    function supportCustomerMeta(brand, cust) {
        return {
            name: cust ? cust.name : "Customer",
            initials: initialsOf(cust ? cust.name : "C"),
            color: (cust && cust.avatarColor) || (brand && brand.accentColor) || "#2563eb",
            time: formatTime()
        };
    }

    function supportAssistantMeta(brand) {
        const isTp = brand && brand.tenantId === "trail-peak";
        return {
            name: isTp ? "TrailPeak AI" : "Nimbus AI",
            initials: isTp ? "TP" : "NC",
            color: (brand && brand.accentColor) || "#2563eb",
            badge: t("aiAgentBadge"),
            time: formatTime()
        };
    }

    async function sendSupportMessage(text) {
        const threadId = activeSupportThreadId();
        const streamEl = document.getElementById("support-chat-stream");
        const brand = activeSupportBrand();
        const cust = activeSupportCustomer(brand);
        const userMeta = supportCustomerMeta(brand, cust);
        const aiMeta = supportAssistantMeta(brand);

        const history = state.support.chatsByThread[threadId] = state.support.chatsByThread[threadId] || [];
        history.push({ role: "user", text, senderMeta: userMeta });

        appendMessageBubble(streamEl, "user", text, userMeta);
        const assistantCtx = createAssistantTurnBlock(streamEl, {
            enableCitations: true,
            enableRufusCards: false,
            senderMeta: aiMeta,
            timestamp: aiMeta.time
        });
        const turnRecord = { role: "assistant", text: "", tools: [], senderMeta: aiMeta, timestamp: aiMeta.time };
        history.push(turnRecord);

        state.support.running = true;
        document.getElementById("btn-support-abort").classList.remove("hidden");

        try {
            await streamAgUiRun("/support/agui/run", {
                threadId,
                messages: [{ role: "user", content: text }]
            }, supportAuthHeaders(), ev => {
                switch (ev.type) {
                    case "TEXT_MESSAGE_START":
                        if (turnRecord.text && !turnRecord.text.endsWith("\n")) {
                            turnRecord.text += "\n\n";
                        }
                        break;
                    case "TEXT_MESSAGE_CONTENT":
                        turnRecord.text += (ev.delta || "");
                        assistantCtx.setHtmlWithCitations(turnRecord.text);
                        break;
                    case "TOOL_CALL_START":
                        turnRecord.tools.push({ id: ev.toolCallId, name: ev.toolCallName, isError: false });
                        assistantCtx.addToolChip(ev.toolCallId, ev.toolCallName);
                        break;
                    case "TOOL_CALL_RESULT": {
                        const isErr = ev.metadata && ev.metadata.isError;
                        const found = turnRecord.tools.find(tl => tl.id === ev.toolCallId);
                        if (found) found.isError = isErr;
                        assistantCtx.finishToolChip(ev.toolCallId, isErr);
                        break;
                    }
                    case "RUN_ERROR": {
                        const errLine = "\n\n" + t("errorPrefix") + (ev.message || "Run failed");
                        turnRecord.text += errLine;
                        assistantCtx.appendText(errLine);
                        break;
                    }
                    case "CUSTOM":
                        if (ev.name === "openhusky:tool_progress" && ev.value) {
                            assistantCtx.setProgress(ev.value.message || "");
                        } else if (ev.name === "openhusky:approval_requested" && ev.value) {
                            document.getElementById("support-approval-status-pill").classList.remove("hidden");
                            loadSupportApprovals();
                            assistantCtx.renderHitlCard(ev.value, async (decision) => {
                                await postJson("/support/agui/approve", {
                                    approvalId: ev.value.approvalId,
                                    decision
                                }, supportAuthHeaders());
                            }, {
                                onReviewInOps: () => {
                                    setSupportMobilePane("ops");
                                    setSupportOpsTab("approvals");
                                }
                            });
                        } else if (ev.name === "openhusky:approval_resolved" && ev.value) {
                            document.getElementById("support-approval-status-pill").classList.add("hidden");
                            assistantCtx.markApprovalResolved(ev.value.approvalId, ev.value.approved);
                            loadSupportApprovals();
                        }
                        break;
                    default:
                        break;
                }
            });
        } catch (err) {
            turnRecord.text += "\n" + t("errorPrefix") + err.message;
            assistantCtx.appendText("\n" + t("errorPrefix") + err.message);
        } finally {
            state.support.running = false;
            document.getElementById("btn-support-abort").classList.add("hidden");
            document.getElementById("support-approval-status-pill").classList.add("hidden");
            refreshSupportOps();
        }
    }

    async function runCrossTenantProbe() {
        const banner = document.getElementById("cross-tenant-probe-result");
        banner.classList.remove("hidden");
        banner.textContent = t("probing403");

        const ownerTenant = state.support.activeTenantId;
        const ownerThreadId = activeSupportThreadId();
        const attackerBrand = state.support.tenants.find(tnt => tnt.tenantId !== ownerTenant) || state.support.tenants[0];
        const attackerUser = attackerBrand.customers[0].customerId;

        const ownerHistory = state.support.chatsByThread[ownerThreadId] || [];
        if (ownerHistory.length === 0) {
            try {
                await streamAgUiRun("/support/agui/run", {
                    threadId: ownerThreadId,
                    messages: [{ role: "user", content: "Hello" }]
                }, supportAuthHeaders(), () => {});
            } catch (_) {
                // ignore
            }
        }

        const resp = await fetch("/support/agui/run", {
            method: "POST",
            headers: Object.assign({ "Content-Type": "application/json" },
                    buildLlmHeaders(supportAuthHeaders(attackerBrand.tenantId, attackerUser))),
            body: JSON.stringify({
                threadId: ownerThreadId,
                messages: [{ role: "user", content: "Cross-tenant hijack probe" }]
            })
        });
        const body = await resp.json().catch(() => ({}));
        banner.innerHTML = `
            <div>
                <strong>${esc(t("probeResultTitle"))}${resp.status}</strong> —
                ${esc(t("probeTriedAccess"))} <code>Bearer ${esc(attackerBrand.tenantId)}:${esc(attackerUser)}</code> ${esc(t("probeTriedThread"))}
                <code>${esc(ownerTenant)}</code> ${esc(t("probeThreadWord"))} <code>${esc(ownerThreadId)}</code> →
                <code>${esc(JSON.stringify(body))}</code>
            </div>
            <button class="btn btn-ghost btn-sm" type="button" onclick="this.parentElement.classList.add('hidden')">${esc(t("btnDismiss"))}</button>
        `;
    }

    async function refreshSupportOps() {
        await Promise.all([loadSupportApprovals(), loadSupportMemory(), loadSupportTraces()]);
    }

    async function runSupportTriage() {
        const view = document.getElementById("support-triage-view");
        view.innerHTML = `<div class="muted-text">${esc(t("runningTriage"))}</div>`;
        try {
            const brand = activeSupportBrand();
            const tk = activeSupportTicket(brand);
            const summaryText = tk ? (state.lang === "zh" && tk.promptZh ? tk.promptZh : tk.prompt) : (brand ? brand.quickPrompts[0] : "");
            const res = await postJson("/support/api/triage", {
                threadId: activeSupportThreadId(),
                summary: summaryText
            }, supportAuthHeaders());
            const tr = res.triage;
            const confPct = Math.round(Number(tr.confidence) * 100);
            view.innerHTML = `
                <div class="triage-grid">
                    <div class="metric-box"><div class="metric-label">${esc(t("metricCategory"))}</div><div class="metric-val">${esc(tr.category)}</div></div>
                    <div class="metric-box"><div class="metric-label">${esc(t("metricSeverity"))}</div><div class="metric-val"><span class="tag tag-warning">${esc(tr.severity)}</span></div></div>
                    <div class="metric-box"><div class="metric-label">${esc(t("metricSentiment"))}</div><div class="metric-val">${esc(tr.sentiment)}</div></div>
                    <div class="metric-box">
                        <div class="metric-label">${esc(t("metricConfidence"))}</div>
                        <div class="metric-val">${confPct}%</div>
                        <div class="confidence-track"><div class="confidence-fill" style="width:${Math.min(100, Math.max(0, confPct))}%;"></div></div>
                    </div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">${esc(t("metricSupervisor"))}</div>
                    <div class="metric-val">${tr.requiresSupervisor ? esc(t("supervisorYes")) : esc(t("supervisorNo"))}</div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">${esc(t("metricCitedPolicies"))}</div>
                    <div style="margin-top:4px; display:flex; flex-wrap:wrap; gap:4px;">
                        ${(tr.citedPolicies || []).map(p => `<button class="cite-pill" type="button" data-triage-cite="${esc(p)}">${esc(p)}</button>`).join("")}
                    </div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">${esc(t("metricRecAction"))}</div>
                    <div style="margin-top:4px; font-size:12px;">${esc(tr.recommendedAction)}</div>
                </div>
            `;
            view.querySelectorAll("[data-triage-cite]").forEach(btn => {
                btn.addEventListener("click", () => highlightCitation(btn.dataset.triageCite));
            });
            loadSupportTraces();
        } catch (err) {
            view.innerHTML = `<div class="tag tag-danger">${esc(err.message)}</div>`;
        }
    }

    function formatApprovalArgsKv(argsJson) {
        try {
            const obj = JSON.parse(argsJson || "{}");
            const rows = [];
            const ref = obj.orderId || obj.invoiceId || obj.referenceId;
            if (ref) rows.push([t("approvalTargetLabel"), String(ref)]);
            if (obj.amount !== undefined) rows.push([t("approvalAmountLabel"), "$" + Number(obj.amount).toFixed(2)]);
            if (obj.reason || obj.summary) rows.push([t("approvalReasonLabel"), String(obj.reason || obj.summary)]);
            if (!rows.length) {
                for (const [k, v] of Object.entries(obj)) {
                    rows.push([k, typeof v === "string" ? v : JSON.stringify(v)]);
                }
            }
            return `
                <div class="hitl-kv-list">
                    ${rows.map(([k, v]) => `<span class="hitl-kv-key">${esc(k)}:</span><span class="hitl-kv-val">${esc(v)}</span>`).join("")}
                </div>
            `;
        } catch (_) {
            return `<div class="hitl-args">${esc(argsJson || "{}")}</div>`;
        }
    }

    async function loadSupportApprovals() {
        const res = await fetch("/support/api/approvals", { headers: buildLlmHeaders(supportAuthHeaders()) });
        const data = await res.json();
        const tenantId = data.tenantId || state.support.activeTenantId;
        const approvals = data.approvals || [];
        const actions = data.actions || [];
        if (data.orders) {
            state.support.ordersByTenant[tenantId] = data.orders;
        }
        state.support.pendingApprovalsCountByTenant[tenantId] = approvals.length;

        document.getElementById("approvals-badge").textContent = approvals.length;
        document.getElementById("approvals-badge").classList.toggle("has-pending", approvals.length > 0);

        const mobileBadge = document.getElementById("mobile-ops-approvals-badge");
        const mobileOpsTab = document.querySelector('#support-mobile-pane-bar [data-support-pane="ops"]');
        if (mobileBadge) {
            mobileBadge.textContent = approvals.length;
            mobileBadge.classList.toggle("has-pending", approvals.length > 0);
        }
        if (mobileOpsTab) {
            mobileOpsTab.classList.toggle("has-pending", approvals.length > 0);
        }

        renderSupportCustomerCrm();
        renderSupportTicketInbox(activeSupportBrand());
        renderSupportTicketContext();

        const container = document.getElementById("support-approvals-view");
        let html = "";
        if (!approvals.length) {
            html += `<div class="muted-text">${esc(t("noPendingApprovals"))}${esc(tenantId)}.</div>`;
        } else {
            html += approvals.map(a => `
                <div class="hitl-card">
                    <div class="hitl-card-title">${esc(t("supervisorApprovalTitle"))} <code>${esc(a.toolName)}</code></div>
                    <div class="muted-text">${esc(t("sessionLabel"))} <code>${esc(a.sessionId)}</code> · ${esc(t("userLabel"))} <code>${esc(a.principalId)}</code></div>
                    ${formatApprovalArgsKv(a.argumentsJson)}
                    <div class="hitl-actions">
                        <button class="btn btn-success btn-sm" data-sup-approve="${esc(a.approvalId)}" type="button">${esc(t("btnApprove"))}</button>
                        <button class="btn btn-danger btn-sm" data-sup-reject="${esc(a.approvalId)}" type="button">${esc(t("btnReject"))}</button>
                    </div>
                </div>
            `).join("");
        }

        if (actions.length) {
            html += `<div class="muted-text" style="margin-top:8px;"><strong>${esc(t("executedActionsTitle"))}</strong></div>`;
            html += actions.map(act => `
                <div class="metric-box">
                    <div style="display:flex; justify-content:space-between; align-items:center; gap:6px;">
                        <span><strong>${esc(act.actionId)}</strong> · <span class="tag tag-success">${esc(act.type)}</span></span>
                        <strong>$${Number(act.amount).toFixed(2)}</strong>
                    </div>
                    <div class="muted-text" style="margin-top:3px;"><code>${esc(act.referenceId)}</code> — ${esc(act.reason)}</div>
                </div>
            `).join("");
        }
        container.innerHTML = html;

        container.querySelectorAll("[data-sup-approve]").forEach(btn => {
            btn.addEventListener("click", async () => {
                await postJson("/support/agui/approve", { approvalId: btn.dataset.supApprove, decision: "APPROVE_ONCE" }, supportAuthHeaders());
                loadSupportApprovals();
            });
        });
        container.querySelectorAll("[data-sup-reject]").forEach(btn => {
            btn.addEventListener("click", async () => {
                await postJson("/support/agui/approve", {
                    approvalId: btn.dataset.supReject,
                    decision: "REJECT",
                    reason: "Rejected by supervisor"
                }, supportAuthHeaders());
                loadSupportApprovals();
            });
        });
    }

    async function loadSupportMemory() {
        const res = await fetch("/support/api/memory?customerId=" + encodeURIComponent(state.support.activeCustomerId), {
            headers: buildLlmHeaders(supportAuthHeaders())
        });
        const data = await res.json();
        const facts = data.facts || [];
        const container = document.getElementById("support-memory-view");
        if (!facts.length) {
            container.innerHTML = `<div class="muted-text">${esc(t("noMemorySaved"))}${esc(data.customerId)}.</div>`;
            return;
        }
        container.innerHTML = facts.map(f => `
            <div class="metric-box">
                <span class="tag tag-info">${esc(f.category)}</span>
                <div style="margin-top:4px; font-weight:600; font-size:12.5px;">${esc(f.fact)}</div>
                <div class="muted-text" style="margin-top:2px;">${esc(t("sessionLabel"))} <code>${esc(f.sourceSessionId)}</code></div>
            </div>
        `).join("");
    }

    async function loadSupportTraces() {
        const res = await fetch("/support/api/traces", { headers: buildLlmHeaders(supportAuthHeaders()) });
        const data = await res.json();
        const spans = data.spans || [];
        const container = document.getElementById("support-traces-view");
        if (!spans.length) {
            container.innerHTML = `<div class="muted-text">${esc(t("noTracesRecorded"))}${esc(data.tenantId)}.</div>`;
            return;
        }
        const byTrace = {};
        for (const s of spans) {
            (byTrace[s.traceId] = byTrace[s.traceId] || []).push(s);
        }
        const html = Object.entries(byTrace).reverse().map(([traceId, list]) => {
            const minStart = Math.min(...list.map(s => s.startEpochNanos));
            const maxEnd = Math.max(...list.map(s => s.endEpochNanos));
            const totalRange = Math.max(1, maxEnd - minStart);
            const ordered = list.slice().sort((a, b) => a.startEpochNanos - b.startEpochNanos);
            return `
                <div class="metric-box">
                    <div class="muted-text" style="margin-bottom:6px;">${esc(t("traceWord"))} <code>${esc(traceId.slice(0, 12))}</code> · ${list.length} ${esc(t("spansWord"))}</div>
                    ${ordered.map(s => {
                        const leftPct = Math.max(0, ((s.startEpochNanos - minStart) / totalRange) * 100);
                        const widthPct = Math.max(4, ((s.endEpochNanos - s.startEpochNanos) / totalRange) * 100);
                        const opClass = s.operation === "chat" ? "chat" : (s.operation === "execute_tool" ? "tool" : "");
                        const isChild = s.operation !== "invoke_agent";
                        const tokens = (s.inputTokens != null || s.outputTokens != null)
                                ? t("inOutFmt")(s.inputTokens || 0, s.outputTokens || 0) : "";
                        return `
                            <div class="span-row ${isChild ? "child" : ""}">
                                <div class="span-head">
                                    <span>${esc(s.name)}</span>
                                    <span>${s.durationMs}ms ${tokens ? "· " + tokens : ""}</span>
                                </div>
                                <div class="span-bar-track">
                                    <div class="span-bar-fill ${opClass}" style="left:${leftPct.toFixed(1)}%;width:${Math.min(100 - leftPct, widthPct).toFixed(1)}%;"></div>
                                </div>
                            </div>
                        `;
                    }).join("")}
                </div>
            `;
        }).join("");
        container.innerHTML = html;
    }

    // ==================== SHARED CHAT DOM HELPERS ====================
    function appendMessageBubble(container, role, text, senderMeta) {
        if (senderMeta) {
            const row = document.createElement("div");
            row.className = "chat-row chat-row-" + role;
            const meta = document.createElement("div");
            meta.className = "chat-meta-line";
            meta.innerHTML = `
                <span class="chat-avatar-sm" style="background:${esc(senderMeta.color || "#2563eb")};">${esc(senderMeta.initials || "?")}</span>
                <span class="chat-sender-name">${esc(senderMeta.name || "")}</span>
                <span>${esc(senderMeta.time || formatTime())}</span>
            `;
            const div = document.createElement("div");
            div.className = "msg-bubble msg-" + role;
            div.textContent = text;
            row.append(meta, div);
            container.appendChild(row);
        } else {
            const div = document.createElement("div");
            div.className = "msg-bubble msg-" + role;
            div.textContent = text;
            container.appendChild(div);
        }
        container.scrollTop = container.scrollHeight;
    }

    function createAssistantTurnBlock(container, optionsOrEnableCitations) {
        const opts = typeof optionsOrEnableCitations === "boolean"
            ? { enableCitations: optionsOrEnableCitations, enableRufusCards: false }
            : (optionsOrEnableCitations || {});
        const enableCitations = Boolean(opts.enableCitations);
        const enableRufusCards = Boolean(opts.enableRufusCards);

        const row = document.createElement("div");
        row.className = "chat-row chat-row-assistant";

        if (opts.senderMeta) {
            const meta = document.createElement("div");
            meta.className = "chat-meta-line";
            meta.innerHTML = `
                <span class="chat-avatar-sm" style="background:${esc(opts.senderMeta.color || "#2563eb")};">${esc(opts.senderMeta.initials || "AI")}</span>
                <span class="chat-sender-name">${esc(opts.senderMeta.name || "AI")}</span>
                ${opts.senderMeta.badge ? `<span class="verified-agent-badge">${esc(opts.senderMeta.badge)}</span>` : ""}
                <span>${esc(opts.timestamp || opts.senderMeta.time || formatTime())}</span>
            `;
            row.appendChild(meta);
        }

        const wrap = document.createElement("div");
        wrap.className = "msg-bubble msg-assistant";

        const toolDetails = document.createElement("details");
        toolDetails.className = "tool-trace-disclosure hidden";
        toolDetails.open = true;
        const toolSummary = document.createElement("summary");
        toolSummary.className = "tool-trace-summary";
        const toolSummaryLabel = document.createElement("span");
        const toolChevron = document.createElement("span");
        toolChevron.className = "tool-trace-chevron";
        toolChevron.textContent = "▸";
        toolSummary.append(toolSummaryLabel, toolChevron);

        const toolsWrap = document.createElement("div");
        toolsWrap.className = "tool-chips-wrap";
        toolDetails.append(toolSummary, toolsWrap);

        const progressEl = document.createElement("div");
        progressEl.className = "tool-progress-note hidden";
        const hitlWrap = document.createElement("div");
        const textEl = document.createElement("div");
        const rufusWrap = document.createElement("div");
        rufusWrap.className = "rufus-cards-wrap hidden";

        wrap.append(toolDetails, progressEl, hitlWrap, textEl, rufusWrap);
        row.appendChild(wrap);
        container.appendChild(row);

        const chips = new Map();
        const hitlCards = new Map();
        let rawText = "";
        let lastRufusKey = "";

        function updateToolSummary() {
            const total = chips.size;
            if (!total) {
                toolDetails.classList.add("hidden");
                return;
            }
            toolDetails.classList.remove("hidden");
            const activeCount = Array.from(chips.values()).filter(e => !e.done).length;
            if (activeCount > 0) {
                toolSummaryLabel.textContent = "⚡ " + t("toolsActiveLabel")(activeCount);
                toolDetails.open = true;
            } else {
                toolSummaryLabel.textContent = "✓ " + t("toolsDoneLabel")(total);
            }
        }

        function renderRufusCards(fullText) {
            if (!enableRufusCards || !state.shop.catalog.length) return;
            const matches = fullText.match(/\bHG-[A-Z]+-[A-Z0-9]+\b/g) || [];
            const seen = [];
            for (const m of matches) {
                if (!seen.includes(m) && state.shop.catalog.some(p => p.sku === m)) {
                    seen.push(m);
                }
            }
            const key = seen.join(",");
            if (key === lastRufusKey) return;
            lastRufusKey = key;

            if (!seen.length) {
                rufusWrap.classList.add("hidden");
                rufusWrap.innerHTML = "";
                return;
            }

            rufusWrap.classList.remove("hidden");
            rufusWrap.innerHTML = `
                <div class="rufus-cards-label">${esc(t("rufusLabel"))}</div>
                <div class="rufus-cards-row">
                    ${seen.map(sku => {
                        const p = state.shop.catalog.find(item => item.sku === sku);
                        const loc = localizedProduct(p);
                        return `
                            <div class="rufus-mini-card">
                                <div class="rufus-mini-head">
                                    <img src="${esc(p.imageUrl)}" alt="${esc(loc.title)}" />
                                    <div style="min-width:0;">
                                        <div class="rufus-mini-title">${esc(loc.title)}</div>
                                    </div>
                                </div>
                                <div class="rufus-mini-meta">
                                    <span>⭐ ${p.rating.toFixed(1)}</span>
                                    <span class="rufus-mini-price">$${p.price.toFixed(2)}</span>
                                </div>
                                <div class="rufus-mini-actions">
                                    <button class="btn btn-secondary btn-xs" data-rufus-pdp="${esc(p.sku)}" type="button">${esc(t("btnDetails"))}</button>
                                    <button class="btn btn-primary btn-xs" data-rufus-add="${esc(p.sku)}" type="button">${esc(t("btnCartShort"))}</button>
                                </div>
                            </div>
                        `;
                    }).join("")}
                </div>
            `;
            rufusWrap.querySelectorAll("[data-rufus-pdp]").forEach(btn => {
                btn.addEventListener("click", () => openProductDetailModal(btn.dataset.rufusPdp));
            });
            rufusWrap.querySelectorAll("[data-rufus-add]").forEach(btn => {
                btn.addEventListener("click", async () => {
                    const snap = await postJson("/shop/api/cart/add", { sku: btn.dataset.rufusAdd, quantity: 1 });
                    applyShopSnapshot(snap);
                    btn.textContent = "✓";
                    setTimeout(() => { btn.textContent = t("btnCartShort"); }, 900);
                });
            });
        }

        return {
            addToolChip(id, name) {
                const chip = document.createElement("span");
                chip.className = "tool-chip";
                chip.textContent = "⚙ " + name;
                toolsWrap.appendChild(chip);
                chips.set(id, { chip, name, done: false });
                updateToolSummary();
                container.scrollTop = container.scrollHeight;
            },
            finishToolChip(id, isError) {
                const entry = chips.get(id);
                if (entry) {
                    entry.done = true;
                    entry.chip.classList.add(isError ? "error" : "done");
                    entry.chip.textContent = (isError ? "✕ " : "✓ ") + entry.name;
                }
                updateToolSummary();
                progressEl.classList.add("hidden");
            },
            setProgress(msg) {
                if (!msg) return;
                progressEl.textContent = msg;
                progressEl.classList.remove("hidden");
                container.scrollTop = container.scrollHeight;
            },
            addNote(msg) {
                const note = document.createElement("div");
                note.className = "msg-system-note";
                note.textContent = msg;
                wrap.insertBefore(note, textEl);
            },
            separateMessageSegment() {
                if (rawText && !rawText.endsWith("\n")) {
                    rawText += "\n\n";
                }
            },
            appendText(delta) {
                rawText += delta;
                this.setHtmlWithCitations(rawText);
            },
            setHtmlWithCitations(fullText) {
                rawText = fullText;
                textEl.innerHTML = renderMarkdownSafe(fullText, enableCitations);
                if (enableCitations) {
                    textEl.querySelectorAll("[data-cite]").forEach(btn => {
                        btn.addEventListener("click", () => highlightCitation(btn.dataset.cite));
                    });
                }
                renderRufusCards(fullText);
                container.scrollTop = container.scrollHeight;
            },
            renderHitlCard(req, onDecision, hitlOpts) {
                const card = document.createElement("div");
                card.className = "hitl-card";
                const reviewBtnHtml = hitlOpts && typeof hitlOpts.onReviewInOps === "function"
                        ? `<button class="btn btn-secondary btn-sm" data-review-ops="1" type="button">${esc(t("btnReviewInOps"))}</button>`
                        : "";
                card.innerHTML = `
                    <div class="hitl-card-title">${esc(t("approvalRequired"))} <code>${esc(req.toolName)}</code></div>
                    ${formatApprovalArgsKv(req.argumentsJson)}
                    <div class="hitl-actions">
                        <button class="btn btn-success btn-sm" data-dec="APPROVE_ONCE" type="button">${esc(t("btnApprove"))}</button>
                        <button class="btn btn-danger btn-sm" data-dec="REJECT" type="button">${esc(t("btnReject"))}</button>
                        ${reviewBtnHtml}
                    </div>
                `;
                card.querySelectorAll("[data-dec]").forEach(btn => {
                    btn.addEventListener("click", async () => {
                        card.querySelectorAll("[data-dec]").forEach(b => b.disabled = true);
                        await onDecision(btn.dataset.dec);
                    });
                });
                const reviewBtn = card.querySelector("[data-review-ops]");
                if (reviewBtn && hitlOpts && typeof hitlOpts.onReviewInOps === "function") {
                    reviewBtn.addEventListener("click", () => hitlOpts.onReviewInOps());
                }
                hitlWrap.appendChild(card);
                hitlCards.set(req.approvalId, card);
                container.scrollTop = container.scrollHeight;
            },
            markApprovalResolved(approvalId, approved) {
                const card = hitlCards.get(approvalId);
                if (card) {
                    const status = document.createElement("div");
                    status.className = approved ? "tag tag-success" : "tag tag-danger";
                    status.style.marginTop = "6px";
                    status.textContent = approved ? t("statusApproved") : t("statusRejected");
                    card.appendChild(status);
                }
            }
        };
    }

    // ==================== UTILITIES ====================
    async function postJson(url, body, extraHeaders) {
        const res = await fetch(url, {
            method: "POST",
            headers: Object.assign({ "Content-Type": "application/json" }, buildLlmHeaders(extraHeaders)),
            body: JSON.stringify(body || {})
        });
        const data = await res.json().catch(() => ({}));
        if (!res.ok) {
            throw new Error(data.error || ("HTTP " + res.status));
        }
        return data;
    }

    function esc(val) {
        return String(val == null ? "" : val)
                .replace(/&/g, "&amp;")
                .replace(/</g, "&lt;")
                .replace(/>/g, "&gt;")
                .replace(/"/g, "&quot;");
    }

    init();
})();
