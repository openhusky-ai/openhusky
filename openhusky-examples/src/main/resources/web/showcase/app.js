(() => {
    "use strict";

    // ==================== STATE ====================
    const state = {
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
            abortController: null
        },
        support: {
            tenants: [],
            activeTenantId: "nimbus-cloud",
            activeCustomerId: "cust-acme-ops",
            threadsByTenant: {},
            chatsByThread: {},
            running: false,
            abortController: null,
            activeCitation: null
        }
    };

    function cryptoRandom() {
        return Math.random().toString(36).slice(2, 10);
    }

    // ==================== INIT & SWITCHER ====================
    async function init() {
        bindGlobalEvents();
        await loadStatus();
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
        bindShopEvents();
        bindSupportEvents();
    }

    async function loadStatus() {
        const res = await fetch("/api/status");
        state.status = await res.json();
        const badge = document.getElementById("llm-mode-badge");
        badge.textContent = state.status.label || "Offline Demo";
        badge.className = "mode-badge " + (state.status.live ? "mode-live" : "mode-mock");
    }

    // ==================== AG-UI SSE STREAM PARSER ====================
    async function streamAgUiRun(url, payload, headers, onEvent, signal) {
        const resp = await fetch(url, {
            method: "POST",
            headers: Object.assign({ "Content-Type": "application/json", "Accept": "text/event-stream" }, headers || {}),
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
        });

        document.getElementById("btn-compare-selected").addEventListener("click", runStructuredComparison);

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
            steerShopRun("Actually under $200");
        });
        document.getElementById("btn-shop-abort").addEventListener("click", () => {
            postJson("/shop/agui/abort", { threadId: state.shop.threadId, reason: "User stopped run" }).catch(() => {});
        });
        document.getElementById("btn-shop-new-chat").addEventListener("click", () => {
            state.shop.threadId = "shop-" + cryptoRandom();
            document.getElementById("shop-chat-stream").innerHTML = "";
        });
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

        const banner = document.getElementById("highlight-banner");
        if (state.shop.highlightedSkus && state.shop.highlightedSkus.length) {
            banner.textContent = "Copilot Pick: " + (state.shop.highlightReason || state.shop.highlightedSkus.join(", "));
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
            .filter(p => !q || p.title.toLowerCase().includes(q) || p.sku.toLowerCase().includes(q) || p.description.toLowerCase().includes(q));

        grid.innerHTML = filtered.map(p => {
            const isPicked = highlightedSet.has(p.sku);
            const checked = state.shop.selectedCompare.has(p.sku) ? "checked" : "";
            return `
                <article class="product-card ${isPicked ? "highlighted" : ""}">
                    ${isPicked ? '<span class="copilot-pick-badge">Copilot Pick</span>' : ""}
                    <div class="product-top">
                        <div class="product-thumb">${productSvg(p.iconKey)}</div>
                        <div class="product-meta">
                            <div class="product-sku">${esc(p.sku)} · ${esc(p.category)}</div>
                            <div class="product-title">${esc(p.title)}</div>
                        </div>
                    </div>
                    <div class="product-desc">${esc(p.description)}</div>
                    <div class="product-specs">${esc(p.specs)}</div>
                    <div class="product-stats">
                        <span class="product-price">$${p.price.toFixed(2)}</span>
                        <span>⭐ ${p.rating.toFixed(1)} (${p.reviewCount}) · ${p.stock} left</span>
                    </div>
                    <div class="product-actions">
                        <label class="compare-check">
                            <input type="checkbox" data-compare-sku="${esc(p.sku)}" ${checked} />
                            Compare
                        </label>
                        <button class="btn btn-primary btn-sm" data-add-sku="${esc(p.sku)}" type="button">Add to Cart</button>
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
            container.innerHTML = '<div class="muted-text">Your cart is empty.</div>';
            return;
        }
        container.innerHTML = items.map(it => `
            <div class="cart-row">
                <div>
                    <strong>${esc(it.title)}</strong> <code>${esc(it.sku)}</code>
                    <div class="muted-text">Qty ${it.quantity} × $${it.price.toFixed(2)} = <strong>$${it.subtotal.toFixed(2)}</strong></div>
                </div>
                <button class="btn btn-ghost btn-sm" data-remove-sku="${esc(it.sku)}" type="button">Remove</button>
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
            list.innerHTML = '<div class="muted-text">No orders placed yet.</div>';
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
        body.innerHTML = '<div class="muted-text">Running typed ProductComparison...</div>';
        try {
            const res = await postJson("/shop/api/compare", { skus });
            const c = res.comparison;
            body.innerHTML = `
                <p class="muted-text" style="margin:4px 0 8px;">${esc(c.summary)}</p>
                <table class="compare-table">
                    <thead>
                        <tr><th>SKU</th><th>Product</th><th>Price</th><th>Rating</th><th>Key Strength</th><th>Tradeoff</th></tr>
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
                <div class="winner-box">
                    <strong>Winner: ${esc(c.winnerSku)}</strong> — ${esc(c.winnerReason)}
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
        document.getElementById("shop-steer-bar").classList.remove("hidden");

        try {
            await streamAgUiRun("/shop/agui/run", {
                threadId: state.shop.threadId,
                messages: [{ role: "user", content: text }]
            }, {}, ev => handleShopAgUiEvent(ev, assistantCtx));
            await loadShopState();
        } catch (err) {
            assistantCtx.appendText("\n\nError: " + err.message);
        } finally {
            state.shop.running = false;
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
            case "CUSTOM":
                if (ev.name === "openhusky:tool_progress" && ev.value) {
                    ctx.setProgress(ev.value.message || "");
                } else if (ev.name === "openhusky:steering_applied" && ev.value) {
                    ctx.addNote("Steered mid-run: \"" + ev.value.steeringText + "\"");
                } else if (ev.name === "openhusky:approval_requested" && ev.value) {
                    ctx.renderHitlCard(ev.value, async (decision) => {
                        await postJson("/shop/agui/approve", {
                            approvalId: ev.value.approvalId,
                            decision
                        });
                    });
                } else if (ev.name === "openhusky:approval_resolved" && ev.value) {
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
            tab.addEventListener("click", () => {
                const target = tab.dataset.ops;
                document.querySelectorAll(".ops-tab").forEach(t => t.classList.toggle("active", t === tab));
                document.querySelectorAll(".ops-pane").forEach(p => p.classList.toggle("active", p.id === "ops-pane-" + target));
            });
        });

        document.getElementById("btn-run-triage").addEventListener("click", runSupportTriage);
        document.getElementById("btn-refresh-approvals").addEventListener("click", loadSupportApprovals);
        document.getElementById("btn-refresh-memory").addEventListener("click", loadSupportMemory);
        document.getElementById("btn-refresh-traces").addEventListener("click", loadSupportTraces);
    }

    async function loadSupportTenants() {
        const res = await fetch("/support/api/tenants");
        const data = await res.json();
        state.support.tenants = data.tenants || [];
        for (const t of state.support.tenants) {
            if (!state.support.threadsByTenant[t.tenantId]) {
                state.support.threadsByTenant[t.tenantId] = "sup-" + t.tenantId + "-" + cryptoRandom();
            }
        }
        const switcher = document.getElementById("support-tenant-switcher");
        switcher.innerHTML = state.support.tenants.map(t => `
            <button class="tenant-btn ${t.tenantId === state.support.activeTenantId ? "active" : ""}"
                    data-tenant="${esc(t.tenantId)}" type="button">${esc(t.displayName)}</button>
        `).join("");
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
        return state.support.tenants.find(t => t.tenantId === state.support.activeTenantId);
    }

    function activeSupportThreadId() {
        const tid = state.support.activeTenantId;
        if (!state.support.threadsByTenant[tid]) {
            state.support.threadsByTenant[tid] = "sup-" + tid + "-" + cryptoRandom();
        }
        return state.support.threadsByTenant[tid];
    }

    function supportAuthHeaders(tenantOverride, userOverride) {
        const t = tenantOverride || state.support.activeTenantId;
        const u = userOverride || state.support.activeCustomerId;
        return { "Authorization": "Bearer " + t + ":" + u };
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
        document.getElementById("support-thread-pill").textContent = "thread: " + activeSupportThreadId();
        if (brand) {
            document.getElementById("support-chat-title").textContent = brand.displayName + " Desk";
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
                    <div class="kb-card-title">📘 Skill: ${esc(sk.name)}</div>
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
        const brand = activeSupportBrand();
        if (brand) renderSupportKb(brand);
        const match = document.querySelector("#support-kb-viewer .kb-card.active-citation");
        if (match) match.scrollIntoView({ behavior: "smooth", block: "nearest" });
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
                const ctx = createAssistantTurnBlock(streamEl);
                for (const t of item.tools || []) {
                    ctx.addToolChip(t.id, t.name);
                    ctx.finishToolChip(t.id, t.isError);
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
                        const found = turnRecord.tools.find(t => t.id === ev.toolCallId);
                        if (found) found.isError = isErr;
                        assistantCtx.finishToolChip(ev.toolCallId, isErr);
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
            turnRecord.text += "\nError: " + err.message;
            assistantCtx.appendText("\nError: " + err.message);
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
        banner.innerHTML = "Probing cross-tenant session isolation...";

        const ownerTenant = state.support.activeTenantId;
        const ownerThreadId = activeSupportThreadId();
        const attackerBrand = state.support.tenants.find(t => t.tenantId !== ownerTenant) || state.support.tenants[0];
        const attackerUser = attackerBrand.customers[0].customerId;

        // Ensure ownerThreadId exists in sharedSessionStore first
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
                    supportAuthHeaders(attackerBrand.tenantId, attackerUser)),
            body: JSON.stringify({
                threadId: ownerThreadId,
                messages: [{ role: "user", content: "Cross-tenant hijack probe" }]
            })
        });
        const body = await resp.json().catch(() => ({}));
        banner.innerHTML = `
            <div>
                <strong>Security Probe Result: HTTP ${resp.status}</strong> —
                Caller <code>Bearer ${esc(attackerBrand.tenantId)}:${esc(attackerUser)}</code> tried to access
                <code>${esc(ownerTenant)}</code> thread <code>${esc(ownerThreadId)}</code> →
                <code>${esc(JSON.stringify(body))}</code>
            </div>
            <button class="btn btn-ghost btn-sm" type="button" onclick="this.parentElement.classList.add('hidden')">Dismiss</button>
        `;
    }

    async function refreshSupportOps() {
        await Promise.all([loadSupportApprovals(), loadSupportMemory(), loadSupportTraces()]);
    }

    async function runSupportTriage() {
        const view = document.getElementById("support-triage-view");
        view.innerHTML = '<div class="muted-text">Running structured TicketTriage...</div>';
        try {
            const res = await postJson("/support/api/triage", {
                threadId: activeSupportThreadId(),
                summary: activeSupportBrand() ? activeSupportBrand().quickPrompts[0] : ""
            }, supportAuthHeaders());
            const t = res.triage;
            view.innerHTML = `
                <div class="triage-grid">
                    <div class="metric-box"><div class="metric-label">Category</div><div class="metric-val">${esc(t.category)}</div></div>
                    <div class="metric-box"><div class="metric-label">Severity</div><div class="metric-val"><span class="tag tag-warning">${esc(t.severity)}</span></div></div>
                    <div class="metric-box"><div class="metric-label">Sentiment</div><div class="metric-val">${esc(t.sentiment)}</div></div>
                    <div class="metric-box"><div class="metric-label">Confidence</div><div class="metric-val">${Math.round(Number(t.confidence) * 100)}%</div></div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">Supervisor Required</div>
                    <div class="metric-val">${t.requiresSupervisor ? "Yes (HITL Guarded)" : "No"}</div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">Cited Policies</div>
                    <div style="margin-top:4px; display:flex; flex-wrap:wrap; gap:4px;">
                        ${(t.citedPolicies || []).map(p => `<span class="cite-pill">${esc(p)}</span>`).join("")}
                    </div>
                </div>
                <div class="metric-box">
                    <div class="metric-label">Recommended Action</div>
                    <div style="margin-top:4px; font-size:12px;">${esc(t.recommendedAction)}</div>
                </div>
            `;
            loadSupportTraces();
        } catch (err) {
            view.innerHTML = `<div class="tag tag-danger">${esc(err.message)}</div>`;
        }
    }

    async function loadSupportApprovals() {
        const res = await fetch("/support/api/approvals", { headers: supportAuthHeaders() });
        const data = await res.json();
        const approvals = data.approvals || [];
        const actions = data.actions || [];
        document.getElementById("approvals-badge").textContent = approvals.length;

        const container = document.getElementById("support-approvals-view");
        let html = "";
        if (!approvals.length) {
            html += '<div class="muted-text">No pending HITL approvals for ' + esc(data.tenantId) + '.</div>';
        } else {
            html += approvals.map(a => `
                <div class="hitl-card">
                    <div class="hitl-card-title">Supervisor Approval: <code>${esc(a.toolName)}</code></div>
                    <div class="muted-text">Session: <code>${esc(a.sessionId)}</code> · User: <code>${esc(a.principalId)}</code></div>
                    <div class="hitl-args">${esc(a.argumentsJson || "{}")}</div>
                    <div class="hitl-actions">
                        <button class="btn btn-success btn-sm" data-sup-approve="${esc(a.approvalId)}" type="button">Approve</button>
                        <button class="btn btn-danger btn-sm" data-sup-reject="${esc(a.approvalId)}" type="button">Reject</button>
                    </div>
                </div>
            `).join("");
        }

        if (actions.length) {
            html += '<div class="muted-text" style="margin-top:8px;"><strong>Executed Actions</strong></div>';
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
            headers: supportAuthHeaders()
        });
        const data = await res.json();
        const facts = data.facts || [];
        const container = document.getElementById("support-memory-view");
        if (!facts.length) {
            container.innerHTML = '<div class="muted-text">No customer memory saved yet for ' + esc(data.customerId) + '.</div>';
            return;
        }
        container.innerHTML = facts.map(f => `
            <div class="metric-box">
                <span class="tag tag-info">${esc(f.category)}</span>
                <div style="margin-top:4px; font-weight:600;">${esc(f.fact)}</div>
                <div class="muted-text">Session: <code>${esc(f.sourceSessionId)}</code></div>
            </div>
        `).join("");
    }

    async function loadSupportTraces() {
        const res = await fetch("/support/api/traces", { headers: supportAuthHeaders() });
        const data = await res.json();
        const spans = data.spans || [];
        const container = document.getElementById("support-traces-view");
        if (!spans.length) {
            container.innerHTML = '<div class="muted-text">No OTel spans recorded yet for ' + esc(data.tenantId) + '.</div>';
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
                    <div class="muted-text" style="margin-bottom:6px;">Trace <code>${esc(traceId.slice(0, 12))}</code> · ${list.length} spans</div>
                    ${ordered.map(s => {
                        const leftPct = Math.max(0, ((s.startEpochNanos - minStart) / totalRange) * 100);
                        const widthPct = Math.max(4, ((s.endEpochNanos - s.startEpochNanos) / totalRange) * 100);
                        const opClass = s.operation === "chat" ? "chat" : (s.operation === "execute_tool" ? "tool" : "");
                        const isChild = s.operation !== "invoke_agent";
                        const tokens = (s.inputTokens != null || s.outputTokens != null)
                                ? `${s.inputTokens || 0} in / ${s.outputTokens || 0} out` : "";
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
            renderHitlCard(req, onDecision) {
                const card = document.createElement("div");
                card.className = "hitl-card";
                card.innerHTML = `
                    <div class="hitl-card-title">Approval Required: <code>${esc(req.toolName)}</code></div>
                    <div class="hitl-args">${esc(req.argumentsJson || "{}")}</div>
                    <div class="hitl-actions">
                        <button class="btn btn-success btn-sm" data-dec="APPROVE_ONCE" type="button">Approve</button>
                        <button class="btn btn-danger btn-sm" data-dec="REJECT" type="button">Reject</button>
                    </div>
                `;
                card.querySelectorAll("[data-dec]").forEach(btn => {
                    btn.addEventListener("click", async () => {
                        card.querySelectorAll("button").forEach(b => b.disabled = true);
                        await onDecision(btn.dataset.dec);
                    });
                });
                hitlWrap.appendChild(card);
                hitlCards.set(req.approvalId, card);
                container.scrollTop = container.scrollHeight;
            },
            markApprovalResolved(approvalId, approved) {
                const card = hitlCards.get(approvalId);
                if (card) {
                    const status = document.createElement("div");
                    status.className = approved ? "tag tag-success" : "tag tag-danger";
                    status.textContent = approved ? "Approved" : "Rejected";
                    card.appendChild(status);
                }
            }
        };
    }

    // ==================== UTILITIES ====================
    async function postJson(url, body, extraHeaders) {
        const res = await fetch(url, {
            method: "POST",
            headers: Object.assign({ "Content-Type": "application/json" }, extraHeaders || {}),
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
