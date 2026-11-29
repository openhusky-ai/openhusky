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
            specs: "224g · 8mm 坡差 · PEBAX 中底"
        },
        "HG-RUN-CLOUD": {
            title: "CloudStride Max 缓震跑鞋",
            desc: "双密度厚底马拉松缓震跑鞋，长距离慢跑轻松省力。",
            specs: "258g · 6mm 坡差 · 双层缓震泡棉"
        },
        "HG-RUN-TRAIL": {
            title: "TerraGrip Trail X 越野跑鞋",
            desc: "4.5mm Vibram 大底齿耳搭配防刺护板，从容应对湿滑技术地形。",
            specs: "272g · 4.5mm 深齿 · 防撕裂鞋面"
        },
        "HG-RUN-AERO": {
            title: "AeroCarbon 碳板竞速鞋",
            desc: "全掌勺型碳纤维板搭配超临界竞速发泡，专为比赛日打造。",
            specs: "196g · 全掌碳板 · 8mm 坡差"
        },
        "HG-AUD-PULSE": {
            title: "HuskyAudio Pulse 降噪耳机",
            desc: "混合 -45dB 自适应主动降噪头戴耳机，48 小时超长续航。",
            specs: "48h 续航 · 蓝牙 5.4 双设备 · USB-C 无损"
        },
        "HG-AUD-STUDIO": {
            title: "AcousticPro Studio 真无线耳机",
            desc: "IPX5 运动防汗真无线耳机，支持空间音频与 6 麦高清通话。",
            specs: "32h 续航盒 · IPX5 防汗 · 6 麦波束成形"
        },
        "HG-AUD-OPEN": {
            title: "AeroBone OpenRun 骨传导耳机",
            desc: "轻羽级钛合金开放式骨传导耳机，路跑安全听清环境音。",
            specs: "26g · IP67 防水 · 10h 续航"
        },
        "HG-DSK-KEY80": {
            title: "KeyForge 75 客制化机械键盘",
            desc: "Gasket 结构 CNC 铝合金 75% 配列机械键盘，支持热插拔轴体。",
            specs: "QMK/VIA · 三模无线 · PBT 键帽"
        },
        "HG-DSK-DOCK": {
            title: "ThunderHub 12 合 1 雷电扩展坞",
            desc: "单线 96W PD 供电雷电 4 扩展坞，支持双 4K60 输出与 2.5G 网口。",
            specs: "96W PD · 双路 4K60 · SD 4.0 · 2.5GbE"
        },
        "HG-DSK-LAMP": {
            title: "HaloBar Pro 屏幕挂灯",
            desc: "非对称光学防眩光屏幕挂灯，配备无线旋钮调光器。",
            specs: "CRI 97+ · 2700K-6500K · 零屏幕反光"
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
            mobileTabChat: "Chat",
            mobileTabOps: "Ops",
            mobileTabKb: "KB",
            btnAskCopilot: "Ask",
            shopAskProductPrompt: (title, sku) => `Tell me about ${title} (${sku}) — is it a good pick?`,
            jumpToCopilotApproval: "Approval required in Copilot",
            jumpToCopilotCart: "Order placed! Continue shopping or open Copilot.",
            btnOpenCopilot: "Copilot →",
            btnReviewInOps: "Review in Ops →",
            offlineDemo: "Offline Demo",
            livePrefix: "Live",
            shopStorefrontTitle: "HuskyGear Storefront",
            catAll: "All",
            catRunning: "Running",
            catAudio: "Audio",
            catDeskTech: "Desk Tech",
            shopSearchPlaceholder: "Filter SKUs...",
            btnCompare: "Compare",
            btnOrders: "Orders",
            btnCart: "Cart",
            cartDrawerTitle: "Live Cart (Synced via AG-UI STATE_DELTA)",
            btnClear: "Clear",
            btnManualCheckout: "Manual Checkout",
            ordersDrawerTitle: "Confirmed Orders",
            btnClose: "Close",
            comparePanelTitle: "Structured Product Comparison",
            shopCopilotTitle: "HuskyGear Shop Copilot",
            shopCopilotSub: "Parallel Tools · Mid-Run Steering · HITL Checkout",
            btnResetChat: "Reset Chat",
            shopChips: [
                "Best running shoes under $250",
                "Add the best value pick to cart & place order",
                "Compare top 2 audio picks"
            ],
            steerStatusLabel: "Agent running — steer mid-flight:",
            btnQuickSteer: 'Steer: "Actually under $200"',
            quickSteerPrompt: "Actually under $200",
            btnStop: "Stop",
            shopInputPlaceholder: "Ask HuskyGear Copilot (e.g. Best running shoes under $250)...",
            btnSend: "Send",
            copilotPick: "Copilot Pick",
            copilotPickPrefix: "Copilot Pick: ",
            leftInStock: "left",
            compareCheckLabel: "Compare",
            btnAddToCart: "Add to Cart",
            cartEmpty: "Your cart is empty.",
            qtyLabel: "Qty",
            btnRemove: "Remove",
            ordersEmpty: "No orders placed yet.",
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
            labelBrandTenant: "Brand Tenant:",
            labelCustomer: "Customer:",
            btnNewSession: "+ New Session",
            threadPrefix: "thread: ",
            btnProbe403: "Test Cross-Tenant Access (403)",
            supportKbTitle: "Skills & Policy SOPs",
            deskSuffix: " Desk",
            statusAwaitingSupervisor: "Awaiting Supervisor",
            supportInputPlaceholder: "Message support desk...",
            tabTriage: "Triage",
            tabApprovals: "Approvals",
            tabMemory: "Memory",
            tabTraces: "OTel Traces",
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
            sessionLabel: "Session:",
            userLabel: "User:",
            executedActionsTitle: "Executed Actions",
            noMemorySaved: "No customer memory saved yet for ",
            noTracesRecorded: "No OTel spans recorded yet for ",
            traceWord: "Trace",
            spansWord: "spans",
            inOutFmt: (i, o) => `${i} in / ${o} out`,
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
            mobileTabOps: "智能运维",
            mobileTabKb: "知识库",
            btnAskCopilot: "问导购",
            shopAskProductPrompt: (title, sku) => `介绍一下 ${title} (${sku})，适合什么需求？`,
            jumpToCopilotApproval: "结算需要您在导购助手中审批",
            jumpToCopilotCart: "订单已提交！可继续浏览或查看导购助手。",
            btnOpenCopilot: "前往导购 →",
            btnReviewInOps: "前往运维审批 →",
            offlineDemo: "离线演示模式",
            livePrefix: "在线",
            shopStorefrontTitle: "HuskyGear 严选商城",
            catAll: "全部",
            catRunning: "跑步装备",
            catAudio: "影音耳机",
            catDeskTech: "桌面外设",
            shopSearchPlaceholder: "搜索商品名称或 SKU...",
            btnCompare: "对比",
            btnOrders: "订单",
            btnCart: "购物车",
            cartDrawerTitle: "实时购物车（AG-UI STATE_DELTA 同步）",
            btnClear: "清空",
            btnManualCheckout: "立即结算",
            ordersDrawerTitle: "已确认订单",
            btnClose: "关闭",
            comparePanelTitle: "结构化商品对比",
            shopCopilotTitle: "HuskyGear 智能导购助手",
            shopCopilotSub: "并行工具调用 · 运行中纠偏 · HITL 人工审批下单",
            btnResetChat: "重置对话",
            shopChips: [
                "推荐 $250 以内最好的跑鞋",
                "把性价比最高的那双加入购物车并下单",
                "对比最热门的两款音频耳机"
            ],
            steerStatusLabel: "智能体运行中 — 实时干预纠偏:",
            btnQuickSteer: '纠偏: "改成 $200 以内"',
            quickSteerPrompt: "改成 $200 以内",
            btnStop: "停止",
            shopInputPlaceholder: "向导购助手提问（如：推荐 $250 以内最好的跑鞋）...",
            btnSend: "发送",
            copilotPick: "AI 精选",
            copilotPickPrefix: "导购推荐: ",
            leftInStock: "件库存",
            compareCheckLabel: "对比",
            btnAddToCart: "加入购物车",
            cartEmpty: "您的购物车为空。",
            qtyLabel: "数量",
            btnRemove: "移除",
            ordersEmpty: "暂无已下单记录。",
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
            labelBrandTenant: "品牌租户:",
            labelCustomer: "当前客户:",
            btnNewSession: "+ 新建会话",
            threadPrefix: "会话: ",
            btnProbe403: "测试跨租户越权拦截 (403)",
            supportKbTitle: "技能与政策 SOP",
            deskSuffix: " 智能客服台",
            statusAwaitingSupervisor: "等待主管审批",
            supportInputPlaceholder: "输入客服咨询内容...",
            tabTriage: "智能分诊",
            tabApprovals: "人工审批",
            tabMemory: "跨会话记忆",
            tabTraces: "OTel 链路",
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
            sessionLabel: "会话：",
            userLabel: "用户：",
            executedActionsTitle: "已执行敏感操作记录",
            noMemorySaved: "当前客户暂无跨会话记忆：",
            noTracesRecorded: "当前租户暂无 OTel 链路数据：",
            traceWord: "链路",
            spansWord: "个 Span",
            inOutFmt: (i, o) => `${i} 输入 / ${o} 输出`,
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
            abortController: null,
            mobilePane: "storefront",
            pendingApprovalCount: 0
        },
        support: {
            tenants: [],
            activeTenantId: "nimbus-cloud",
            activeCustomerId: "cust-acme-ops",
            threadsByTenant: {},
            chatsByThread: {},
            running: false,
            abortController: null,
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
            if (e.key === "Escape" && !modal.classList.contains("hidden")) {
                closeLlmModal();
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

    // ==================== DEMO 1: SHOP COPILOT ====================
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

        document.getElementById("btn-toggle-cart").addEventListener("click", () => {
            document.getElementById("shop-cart-drawer").classList.toggle("hidden");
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
        if (state.lang !== "zh") {
            return { title: p.title, desc: p.description, specs: p.specs, category: p.category };
        }
        const zh = SHOP_ZH_META[p.sku];
        const catMap = { "Running": t("catRunning"), "Audio": t("catAudio"), "Desk Tech": t("catDeskTech") };
        return {
            title: zh ? zh.title : p.title,
            desc: zh ? zh.desc : p.description,
            specs: zh ? zh.specs : p.specs,
            category: catMap[p.category] || p.category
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
                        || loc.title.toLowerCase().includes(q)
                        || loc.desc.toLowerCase().includes(q);
            });

        grid.innerHTML = filtered.map(p => {
            const loc = localizedProduct(p);
            const isPicked = highlightedSet.has(p.sku);
            const checked = state.shop.selectedCompare.has(p.sku) ? "checked" : "";
            return `
                <article class="product-card ${isPicked ? "highlighted" : ""}">
                    ${isPicked ? `<span class="copilot-pick-badge">${esc(t("copilotPick"))}</span>` : ""}
                    <div class="product-top">
                        <div class="product-thumb">${productSvg(p.iconKey)}</div>
                        <div class="product-meta">
                            <div class="product-sku">${esc(p.sku)} · ${esc(loc.category)}</div>
                            <div class="product-title">${esc(loc.title)}</div>
                        </div>
                    </div>
                    <div class="product-desc">${esc(loc.desc)}</div>
                    <div class="product-specs">${esc(loc.specs)}</div>
                    <div class="product-stats">
                        <span class="product-price">$${p.price.toFixed(2)}</span>
                        <span>⭐ ${p.rating.toFixed(1)} (${p.reviewCount}) · ${p.stock} ${esc(t("leftInStock"))}</span>
                    </div>
                    <div class="product-actions">
                        <label class="compare-check">
                            <input type="checkbox" data-compare-sku="${esc(p.sku)}" ${checked} />
                            ${esc(t("compareCheckLabel"))}
                        </label>
                        <div class="product-actions-right">
                            <button class="btn btn-ghost btn-sm" data-ask-sku="${esc(p.sku)}" type="button">✨ ${esc(t("btnAskCopilot"))}</button>
                            <button class="btn btn-primary btn-sm" data-add-sku="${esc(p.sku)}" type="button">${esc(t("btnAddToCart"))}</button>
                        </div>
                    </div>
                </article>
            `;
        }).join("");

        grid.querySelectorAll("[data-add-sku]").forEach(btn => {
            btn.addEventListener("click", async () => {
                const snap = await postJson("/shop/api/cart/add", { sku: btn.dataset.addSku, quantity: 1 });
                applyShopSnapshot(snap);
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
        const items = state.shop.cart.items || [];
        if (!items.length) {
            container.innerHTML = `<div class="muted-text">${esc(t("cartEmpty"))}</div>`;
            return;
        }
        container.innerHTML = items.map(it => `
            <div class="cart-row">
                <div>
                    <strong>${esc(it.title)}</strong> <code>${esc(it.sku)}</code>
                    <div class="muted-text">${esc(t("qtyLabel"))} ${it.quantity} × $${it.price.toFixed(2)} = <strong>$${it.subtotal.toFixed(2)}</strong></div>
                </div>
                <button class="btn btn-ghost btn-sm" data-remove-sku="${esc(it.sku)}" type="button">${esc(t("btnRemove"))}</button>
            </div>
        `).join("");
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
                <div>
                    <strong>${esc(o.orderId)}</strong> <span class="tag tag-success">${esc(o.status)}</span>
                    <div class="muted-text">${o.items.map(i => `${i.quantity}× ${esc(i.title)}`).join(", ")}</div>
                </div>
                <strong>$${Number(o.total).toFixed(2)}</strong>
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
                                <th>${esc(t("thSku"))}</th>
                                <th>${esc(t("thProduct"))}</th>
                                <th>${esc(t("thPrice"))}</th>
                                <th>${esc(t("thRating"))}</th>
                                <th>${esc(t("thStrength"))}</th>
                                <th>${esc(t("thTradeoff"))}</th>
                            </tr>
                        </thead>
                        <tbody>
                            ${(c.rows || []).map(r => `
                                <tr>
                                    <td><code>${esc(r.sku)}</code></td>
                                    <td><strong>${esc(r.title)}</strong></td>
                                    <td>$${Number(r.price).toFixed(2)}</td>
                                    <td>${Number(r.rating).toFixed(1)}★</td>
                                    <td>${esc(r.keyStrength)}</td>
                                    <td>${esc(r.tradeoff)}</td>
                                </tr>
                            `).join("")}
                        </tbody>
                    </table>
                </div>
                <div class="winner-box">
                    <strong>${esc(t("winnerLabel"))}: ${esc(c.winnerSku)}</strong> — ${esc(c.winnerReason)}
                </div>
            `;
        } catch (err) {
            body.innerHTML = `<div class="tag tag-danger">${esc(err.message)}</div>`;
        }
    }

    async function sendShopMessage(text) {
        const streamEl = document.getElementById("shop-chat-stream");
        appendMessageBubble(streamEl, "user", text);
        const assistantCtx = createAssistantTurnBlock(streamEl);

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

    // ==================== DEMO 2: ENTERPRISE SUPPORT DESK ====================
    function bindSupportEvents() {
        document.getElementById("support-customer-select").addEventListener("change", e => {
            state.support.activeCustomerId = e.target.value;
            renderSupportHeader();
            refreshSupportOps();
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

        const custSel = document.getElementById("support-customer-select");
        custSel.innerHTML = (brand.customers || []).map(c => `
            <option value="${esc(c.customerId)}" ${c.customerId === state.support.activeCustomerId ? "selected" : ""}>
                ${esc(c.name)} (${esc(c.tier)})
            </option>
        `).join("");

        renderSupportHeader();
        renderSupportKb(brand);
        renderSupportChips(brand);
        renderSupportChatHistory();
    }

    function renderSupportHeader() {
        const brand = activeSupportBrand();
        document.getElementById("support-thread-pill").textContent = t("threadPrefix") + activeSupportThreadId();
        if (brand) {
            document.getElementById("support-chat-title").textContent = brand.displayName + t("deskSuffix");
            document.getElementById("support-chat-subtitle").textContent =
                    brand.industry + " · TENANT_ISOLATED · Bearer " + brand.tenantId + ":" + state.support.activeCustomerId;
        }
    }

    function renderSupportKb(brand) {
        const viewer = document.getElementById("support-kb-viewer");
        const skillsHtml = (brand.skills || []).map(sk => {
            const resourcesHtml = Object.entries(sk.resources || {}).map(([path, content]) => `
                <div class="kb-card ${isCitationActive(path) ? "active-citation" : ""}" data-kb-key="${esc(path)}">
                    <div class="kb-card-title">📄 ${esc(sk.name)} / ${esc(path)}</div>
                    <pre>${esc(content)}</pre>
                </div>
            `).join("");
            return `
                <div class="kb-card ${isCitationActive(sk.name) ? "active-citation" : ""}" data-kb-key="${esc(sk.name)}">
                    <div class="kb-card-title">📘 ${esc(t("skillPrefix"))}${esc(sk.name)}</div>
                    <div class="muted-text">${esc(sk.description)}</div>
                    <pre>${esc(sk.body)}</pre>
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
            btn.addEventListener("click", () => sendSupportMessage(btn.dataset.supPrompt));
        });
    }

    function renderSupportChatHistory() {
        const streamEl = document.getElementById("support-chat-stream");
        streamEl.innerHTML = "";
        const threadId = activeSupportThreadId();
        const saved = state.support.chatsByThread[threadId] || [];
        for (const item of saved) {
            if (item.role === "user") {
                appendMessageBubble(streamEl, "user", item.text);
            } else {
                const ctx = createAssistantTurnBlock(streamEl, true);
                for (const tool of item.tools || []) {
                    ctx.addToolChip(tool.id, tool.name);
                    ctx.finishToolChip(tool.id, tool.isError);
                }
                ctx.setHtmlWithCitations(item.text);
            }
        }
    }

    async function sendSupportMessage(text) {
        const threadId = activeSupportThreadId();
        const streamEl = document.getElementById("support-chat-stream");
        const history = state.support.chatsByThread[threadId] = state.support.chatsByThread[threadId] || [];
        history.push({ role: "user", text });

        appendMessageBubble(streamEl, "user", text);
        const assistantCtx = createAssistantTurnBlock(streamEl, true);
        const turnRecord = { role: "assistant", text: "", tools: [] };
        history.push(turnRecord);

        state.support.running = true;
        document.getElementById("btn-support-abort").classList.remove("hidden");

        try {
            await streamAgUiRun("/support/agui/run", {
                threadId,
                messages: [{ role: "user", content: text }]
            }, supportAuthHeaders(), ev => {
                switch (ev.type) {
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
            const res = await postJson("/support/api/triage", {
                threadId: activeSupportThreadId(),
                summary: brand ? brand.quickPrompts[0] : ""
            }, supportAuthHeaders());
            const tr = res.triage;
            view.innerHTML = `
                <div class="triage-grid">
                    <div class="metric-box"><div class="metric-label">${esc(t("metricCategory"))}</div><div class="metric-val">${esc(tr.category)}</div></div>
                    <div class="metric-box"><div class="metric-label">${esc(t("metricSeverity"))}</div><div class="metric-val"><span class="tag tag-warning">${esc(tr.severity)}</span></div></div>
                    <div class="metric-box"><div class="metric-label">${esc(t("metricSentiment"))}</div><div class="metric-val">${esc(tr.sentiment)}</div></div>
                    <div class="metric-box"><div class="metric-label">${esc(t("metricConfidence"))}</div><div class="metric-val">${Math.round(Number(tr.confidence) * 100)}%</div></div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">${esc(t("metricSupervisor"))}</div>
                    <div class="metric-val">${tr.requiresSupervisor ? esc(t("supervisorYes")) : esc(t("supervisorNo"))}</div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">${esc(t("metricCitedPolicies"))}</div>
                    <div style="margin-top:4px; display:flex; flex-wrap:wrap; gap:4px;">
                        ${(tr.citedPolicies || []).map(p => `<span class="cite-pill">${esc(p)}</span>`).join("")}
                    </div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">${esc(t("metricRecAction"))}</div>
                    <div style="margin-top:4px; font-size:12px;">${esc(tr.recommendedAction)}</div>
                </div>
            `;
            loadSupportTraces();
        } catch (err) {
            view.innerHTML = `<div class="tag tag-danger">${esc(err.message)}</div>`;
        }
    }

    async function loadSupportApprovals() {
        const res = await fetch("/support/api/approvals", { headers: buildLlmHeaders(supportAuthHeaders()) });
        const data = await res.json();
        const approvals = data.approvals || [];
        const actions = data.actions || [];
        document.getElementById("approvals-badge").textContent = approvals.length;
        const mobileBadge = document.getElementById("mobile-ops-approvals-badge");
        const mobileOpsTab = document.querySelector('#support-mobile-pane-bar [data-support-pane="ops"]');
        if (mobileBadge) {
            mobileBadge.textContent = approvals.length;
            mobileBadge.classList.toggle("has-pending", approvals.length > 0);
        }
        if (mobileOpsTab) {
            mobileOpsTab.classList.toggle("has-pending", approvals.length > 0);
        }

        const container = document.getElementById("support-approvals-view");
        let html = "";
        if (!approvals.length) {
            html += `<div class="muted-text">${esc(t("noPendingApprovals"))}${esc(data.tenantId)}.</div>`;
        } else {
            html += approvals.map(a => `
                <div class="hitl-card">
                    <div class="hitl-card-title">${esc(t("supervisorApprovalTitle"))} <code>${esc(a.toolName)}</code></div>
                    <div class="muted-text">${esc(t("sessionLabel"))} <code>${esc(a.sessionId)}</code> · ${esc(t("userLabel"))} <code>${esc(a.principalId)}</code></div>
                    <div class="hitl-args">${esc(a.argumentsJson || "{}")}</div>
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
                    <strong>${esc(act.actionId)}</strong> · ${esc(act.type)} ($${Number(act.amount).toFixed(2)})
                    <div class="muted-text">${esc(act.referenceId)} — ${esc(act.reason)}</div>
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
                <div style="margin-top:4px; font-weight:600;">${esc(f.fact)}</div>
                <div class="muted-text">${esc(t("sessionLabel"))} <code>${esc(f.sourceSessionId)}</code></div>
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
    function appendMessageBubble(container, role, text) {
        const div = document.createElement("div");
        div.className = "msg-bubble msg-" + role;
        div.textContent = text;
        container.appendChild(div);
        container.scrollTop = container.scrollHeight;
    }

    function createAssistantTurnBlock(container, enableCitations) {
        const wrap = document.createElement("div");
        wrap.className = "msg-bubble msg-assistant";

        const toolsWrap = document.createElement("div");
        toolsWrap.className = "tool-chips-wrap";
        const progressEl = document.createElement("div");
        progressEl.className = "tool-progress-note hidden";
        const hitlWrap = document.createElement("div");
        const textEl = document.createElement("div");
        textEl.style.whiteSpace = "pre-wrap";

        wrap.append(toolsWrap, progressEl, hitlWrap, textEl);
        container.appendChild(wrap);

        const chips = new Map();
        const hitlCards = new Map();
        let rawText = "";

        return {
            addToolChip(id, name) {
                const chip = document.createElement("span");
                chip.className = "tool-chip";
                chip.textContent = "⚙ " + name;
                toolsWrap.appendChild(chip);
                chips.set(id, { chip, name });
                container.scrollTop = container.scrollHeight;
            },
            finishToolChip(id, isError) {
                const entry = chips.get(id);
                if (entry) {
                    entry.chip.classList.add(isError ? "error" : "done");
                    entry.chip.textContent = (isError ? "✕ " : "✓ ") + entry.name;
                }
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
            appendText(delta) {
                rawText += delta;
                if (enableCitations) this.setHtmlWithCitations(rawText);
                else textEl.textContent = rawText;
                container.scrollTop = container.scrollHeight;
            },
            setHtmlWithCitations(fullText) {
                rawText = fullText;
                const html = esc(fullText).replace(/\[([^\]]+)\]/g, (_, c) =>
                        `<button class="cite-pill" type="button" data-cite="${esc(c)}">[${esc(c)}]</button>`);
                textEl.innerHTML = html;
                textEl.querySelectorAll("[data-cite]").forEach(btn => {
                    btn.addEventListener("click", () => highlightCitation(btn.dataset.cite));
                });
                container.scrollTop = container.scrollHeight;
            },
            renderHitlCard(req, onDecision, opts) {
                const card = document.createElement("div");
                card.className = "hitl-card";
                const reviewBtnHtml = opts && typeof opts.onReviewInOps === "function"
                        ? `<button class="btn btn-secondary btn-sm" data-review-ops="1" type="button">${esc(t("btnReviewInOps"))}</button>`
                        : "";
                card.innerHTML = `
                    <div class="hitl-card-title">${esc(t("approvalRequired"))} <code>${esc(req.toolName)}</code></div>
                    <div class="hitl-args">${esc(req.argumentsJson || "{}")}</div>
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
                if (reviewBtn && opts && typeof opts.onReviewInOps === "function") {
                    reviewBtn.addEventListener("click", () => opts.onReviewInOps());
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

    function productSvg(iconKey) {
        switch (iconKey) {
            case "shoe":
                return '<svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M3 16h18v2a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-2Zm2 0 2-7 3 2 4-4 5 5v4"/></svg>';
            case "headphones":
                return '<svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M4 14v-2a8 8 0 0 1 16 0v2"/><rect x="3" y="13" width="4" height="7" rx="2"/><rect x="17" y="13" width="4" height="7" rx="2"/></svg>';
            case "earbuds":
                return '<svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><circle cx="8" cy="9" r="3"/><path d="M8 12v7"/><circle cx="16" cy="9" r="3"/><path d="M16 12v7"/></svg>';
            case "keyboard":
                return '<svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><rect x="2" y="6" width="20" height="12" rx="2"/><path d="M6 10h.01M10 10h.01M14 10h.01M18 10h.01M8 14h8"/></svg>';
            case "dock":
                return '<svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><rect x="3" y="8" width="18" height="8" rx="2"/><path d="M7 12h2M12 12h5"/></svg>';
            default:
                return '<svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="M4 7h16l-2 10H6L4 7Z"/><path d="M9 17v3M15 17v3"/></svg>';
        }
    }

    init();
})();
