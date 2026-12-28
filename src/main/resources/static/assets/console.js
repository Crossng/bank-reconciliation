import { createClient, RequestError } from "./api.js";

const $ = id => document.getElementById(id);
const MAX_BULK_SELECTION = 100;
const request = createClient();
const batchStatus = { WAITING: "待对账", FAILED: "执行失败", SUCCEEDED: "已完成" };
const caseStatus = { OPEN: "待处理", IN_REVIEW: "待复核", CLOSED: "已关闭" };
const kinds = {
    INTERNAL_ONLY: "内部单边",
    CHANNEL_ONLY: "渠道单边",
    AMOUNT_MISMATCH: "金额不符",
    CURRENCY_MISMATCH: "币种不符"
};
const timeFormat = new Intl.DateTimeFormat("zh-CN", {
    dateStyle: "short", timeStyle: "short", timeZone: "Asia/Shanghai", hourCycle: "h23"
});
const dateFormat = new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai" });

const state = {
    request: null, session: null, date: dateFormat.format(new Date()),
    batch: null, summary: null, filters: new URLSearchParams(),
    view: "workspace", cases: [], caseCursor: null, detail: null,
    inbox: [], inboxCursor: null, inboxFilters: new URLSearchParams(),
    history: [], historyCursor: null, historyStatus: "",
    selectedWorkspaceIds: new Set(), selectedInboxIds: new Set(),
    busy: false
};

function element(tag, text, className) {
    const node = document.createElement(tag);
    if (text != null) node.textContent = text;
    if (className) node.className = className;
    return node;
}

function statusText(value, label) {
    return element("span", label, "status " + value.toLowerCase().replaceAll("_", "-"));
}

function rowButton(label, action) {
    const button = element("button", label, "link-button");
    button.type = "button";
    button.addEventListener("click", action);
    return button;
}

function tableRow(cells) {
    const row = element("tr");
    for (const value of cells) {
        const cell = element("td");
        cell.append(value instanceof Node ? value : String(value ?? "—"));
        row.append(cell);
    }
    return row;
}

function emptyRow(text, columns) {
    const row = element("tr");
    const cell = element("td", text, "empty");
    cell.colSpan = columns;
    row.append(cell);
    return row;
}

function message(target, text, error = false) {
    const node = $(target);
    node.textContent = text ?? "";
    node.hidden = !text;
    node.classList.toggle("error", error);
}

function datePath() {
    return "/api/batches/" + encodeURIComponent(state.date);
}

function isOperator() {
    return state.session?.role === "OPERATOR";
}

function isEligibleForRole(item) {
    if (!state.session) return false;
    return isOperator() ? item.status === "OPEN" : item.status === "IN_REVIEW";
}

function updateBulkBar(scope) {
    const selected = scope === "workspace" ? state.selectedWorkspaceIds : state.selectedInboxIds;
    const items = scope === "workspace" ? state.cases : state.inbox;
    const eligible = items.filter(isEligibleForRole);
    const bar = $(scope + "-bulk-bar");
    const selectAll = $(scope + "-select-all");
    bar.hidden = selected.size === 0;
    $(scope + "-bulk-count").textContent = "已选 " + selected.size + " / " + MAX_BULK_SELECTION + " 条";
    $(scope + "-bulk-submit").hidden = !isOperator();
    $(scope + "-bulk-review").hidden = isOperator();
    $(scope + "-bulk-return").hidden = isOperator();
    selectAll.disabled = state.busy || eligible.length === 0;
    const selectableCap = Math.min(eligible.length, MAX_BULK_SELECTION);
    selectAll.checked = eligible.length > 0 && (eligible.every(item => selected.has(item.id)) || selected.size >= selectableCap && selectableCap === MAX_BULK_SELECTION);
    selectAll.indeterminate = !selectAll.checked && eligible.some(item => selected.has(item.id));
    for (const control of bar.querySelectorAll("input, button")) control.disabled = state.busy;
}

function updateControls() {
    const batch = state.batch?.batch;
    const imports = state.batch?.imports ?? [];
    const button = $("run");
    button.hidden = !!state.session && !isOperator();
    button.disabled = state.busy || imports.length !== 2 || batch?.status === "SUCCEEDED";
    button.textContent = batch?.status === "FAILED" ? "重跑对账" : "执行对账";
    for (const control of document.querySelectorAll(
        "#date-form input, #date-form button, #filters select, #filters input, #filters button,"
        + " #inbox-filters select, #inbox-filters input, #inbox-filters button,"
        + " #history-status-filter, #signout, .nav-button, #refresh-history, #refresh-inbox,"
        + " #more-cases, #more-history, #more-inbox, .link-button, .summary-chip, .row-checkbox"
    )) control.disabled = state.busy;
    $("export").disabled = state.busy || batch?.status !== "SUCCEEDED";
    for (const id of ["internal-form", "channel-form"]) {
        const uploads = $(id).querySelector(".upload-inputs");
        uploads.hidden = !isOperator() || batch?.status === "SUCCEEDED";
        for (const control of uploads.querySelectorAll("input, button")) control.disabled = state.busy;
    }
    for (const id of ["submit-case", "review-case", "return-case"]) $(id).disabled = state.busy;
    updateBulkBar("workspace");
    updateBulkBar("inbox");
}

async function operate(task, errorTarget = "notification") {
    if (state.busy) return;
    state.busy = true;
    updateControls();
    message(errorTarget, "");
    try {
        await task();
    } catch (error) {
        if (error instanceof RequestError && error.status === 401 && state.session) {
            signOut();
            message("login-error", "登录失效，请重新登录。", true);
        } else {
            const text = error instanceof RequestError ? error.message : "操作未完成，请检查服务是否正在运行后重试。";
            message(errorTarget, text, true);
        }
    } finally {
        state.busy = false;
        updateControls();
    }
}

function signOut() {
    state.request = null;
    state.session = null;
    state.batch = null;
    state.summary = null;
    state.detail = null;
    state.cases = [];
    state.inbox = [];
    state.history = [];
    state.caseCursor = null;
    state.inboxCursor = null;
    state.historyCursor = null;
    state.selectedWorkspaceIds.clear();
    state.selectedInboxIds.clear();
    $("inbox-badge").hidden = true;
    $("inbox-badge").textContent = "";
    $("login-form").elements.password.value = "";
    if ($("case-dialog").open) $("case-dialog").close();
    $("console").hidden = true;
    $("login").hidden = false;
    $("login-form").elements.username.focus();
}

function showView(name) {
    state.view = name;
    for (const view of ["workspace", "inbox", "history"]) {
        $(view).hidden = view !== name;
        const tab = $(view + "-tab");
        tab.classList.toggle("selected", view === name);
        if (view === name) tab.setAttribute("aria-current", "page");
        else tab.removeAttribute("aria-current");
    }
}

async function refreshInboxBadge() {
    if (!state.session) return;
    try {
        const result = await state.request("/api/discrepancies/inbox/count");
        const badge = $("inbox-badge");
        badge.textContent = result.count > 99 ? "99+" : String(result.count);
        badge.hidden = result.count === 0;
    } catch {
        // Badge refresh is non-blocking.
    }
}

function renderSummary() {
    const strip = $("summary-strip");
    const badge = $("batch-resolved-badge");
    const summary = state.summary;
    if (!summary || state.batch?.batch?.status !== "SUCCEEDED") {
        strip.hidden = true;
        badge.hidden = true;
        return;
    }
    badge.hidden = !summary.resolved;
    strip.hidden = false;

    const chips = [
        ["", "全部 " + summary.totalCount],
        ["OPEN", "待处理 " + summary.openCount],
        ["IN_REVIEW", "待复核 " + summary.inReviewCount],
        ["CLOSED", "已关闭 " + summary.closedCount]
    ];
    const currentStatus = state.filters.get("status") ?? "";
    $("summary-counts").replaceChildren(...chips.map(([statusValue, label]) => {
        const button = element("button", label, "summary-chip" + (currentStatus === statusValue ? " active" : ""));
        button.type = "button";
        button.addEventListener("click", () => operate(async () => {
            $("filters").elements.status.value = statusValue;
            if (statusValue) state.filters.set("status", statusValue);
            else state.filters.delete("status");
            await loadCases();
            renderSummary();
        }));
        return button;
    }));

    const exposures = summary.currencies ?? [];
    const exposureList = $("exposure-list");
    if (exposures.length === 0) {
        exposureList.replaceChildren(element("span", "无差错资金敞口", "exposure-empty"));
    } else {
        exposureList.replaceChildren(...exposures.map(item => {
            const sign = !item.netDifferenceText.startsWith("-") && item.netDifferenceText !== "0.00" ? "+" : "";
            return element("span",
                item.currency + " 内部 " + item.internalTotalText + " / 渠道 " + item.channelTotalText
                + " / 净差 " + sign + item.netDifferenceText,
                "exposure-item");
        }));
    }
}

async function loadSummary() {
    if (state.batch?.batch?.status === "SUCCEEDED") {
        state.summary = await state.request(datePath() + "/discrepancies/summary");
    } else {
        state.summary = null;
    }
    renderSummary();
}

function renderBatch() {
    const batch = state.batch?.batch;
    const imports = state.batch?.imports ?? [];
    $("batch-status").replaceChildren(statusText(batch?.status ?? "new", batchStatus[batch?.status] ?? "未建批次"));
    $("import-count").textContent = imports.length + " / 2";
    $("difference-count").textContent = batch?.status === "SUCCEEDED" ? batch.differenceCount : "—";
    $("attempt-count").textContent = batch?.attemptCount ?? 0;
    const instruction = $("batch-instruction");
    const failed = batch?.status === "FAILED";
    instruction.hidden = !failed && (!isOperator() || imports.length === 2);
    instruction.classList.toggle("failure", failed);
    instruction.textContent = failed
        ? "本次执行失败，导入数据已保留。"
        : "两份 UTF-8 CSV 账单导入后可执行对账。";
    for (const source of ["INTERNAL", "CHANNEL"]) {
        const item = imports.find(entry => entry.source === source);
        const receipt = $(source.toLowerCase() + "-receipt");
        if (item) {
            receipt.replaceChildren(statusText("imported", "已导入"), " · ",
                element("strong", item.rowCount + " 笔"), " · " + item.importedBy + " · "
                + timeFormat.format(new Date(item.importedAt)));
        } else {
            receipt.replaceChildren(statusText("new", "尚未导入"));
        }
    }
    updateControls();
}

async function loadBatch() {
    state.batch = null;
    state.summary = null;
    state.cases = [];
    state.caseCursor = null;
    state.selectedWorkspaceIds.clear();
    renderBatch();
    renderSummary();
    $("case-rows").replaceChildren(emptyRow("正在查询批次与差错…", 6));
    $("case-count").textContent = "";
    $("more-cases").hidden = true;
    try {
        try {
            state.batch = await state.request(datePath());
        } catch (error) {
            if (!(error instanceof RequestError && error.status === 404)) throw error;
        }
        renderBatch();
        await Promise.all([loadCases(), loadSummary()]);
    } catch (error) {
        $("case-rows").replaceChildren(emptyRow("查询未完成，请重新查询批次。", 6));
        throw error;
    }
}

function amount(item, source) {
    const value = item[source + "AmountText"];
    const amountText = element("span", value ?? "—", "amount-text");
    if (value != null) {
        amountText.append(" ", element("span", item[source + "Currency"], "currency"));
    }
    return amountText;
}

function caseLink(item) {
    const details = rowButton(item.transactionId, () => operate(() => showCase(item.id)));
    details.classList.add("transaction-id");
    details.dataset.caseId = item.id;
    details.setAttribute("aria-label", "查看详情 " + item.transactionId);
    return details;
}

function selectionBox(item, scope) {
    const selected = scope === "workspace" ? state.selectedWorkspaceIds : state.selectedInboxIds;
    const checkbox = element("input", null, "row-checkbox");
    checkbox.type = "checkbox";
    checkbox.setAttribute("aria-label", "选择差错 " + item.transactionId);
    if (!isEligibleForRole(item)) {
        checkbox.disabled = true;
        checkbox.hidden = true;
    } else {
        checkbox.checked = selected.has(item.id);
        checkbox.addEventListener("change", () => {
            if (checkbox.checked) {
                if (selected.size >= MAX_BULK_SELECTION) {
                    checkbox.checked = false;
                    message("notification", "单次批量处理最多选择 " + MAX_BULK_SELECTION + " 条差错。", true);
                    return;
                }
                selected.add(item.id);
            } else {
                selected.delete(item.id);
            }
            updateBulkBar(scope);
        });
    }
    return checkbox;
}

function renderCases() {
    const rows = state.cases.map(item => tableRow([
        selectionBox(item, "workspace"),
        caseLink(item), kinds[item.kind], amount(item, "internal"), amount(item, "channel"),
        statusText(item.status, caseStatus[item.status])
    ]));
    const empty = state.batch?.batch.status === "SUCCEEDED" ? "当前筛选条件下没有差错。" : "批次完成对账后显示差错。";
    $("case-rows").replaceChildren(...(rows.length ? rows : [emptyRow(empty, 6)]));
    $("case-count").textContent = "已显示 " + rows.length + " 条";
    $("more-cases").hidden = state.caseCursor == null;
    updateBulkBar("workspace");
}

async function loadCases(append = false) {
    if (!append) state.selectedWorkspaceIds.clear();
    if (state.batch?.batch.status === "SUCCEEDED") {
        const query = new URLSearchParams(state.filters);
        query.set("limit", "15");
        if (append) query.set("afterId", state.caseCursor);
        const page = await state.request(datePath() + "/discrepancies?" + query);
        state.cases = append ? state.cases.concat(page.items) : page.items;
        state.caseCursor = page.nextAfterId;
    } else {
        state.cases = [];
        state.caseCursor = null;
    }
    renderCases();
}

async function loadInbox(append = false) {
    const waiting = isOperator() ? "待处理" : "待复核";
    $("inbox-context").textContent = waiting + "差错按业务日期从早到晚排列。";
    const query = new URLSearchParams(state.inboxFilters);
    query.set("limit", "25");
    if (append) {
        query.set("afterDate", state.inboxCursor.businessDate);
        query.set("afterId", state.inboxCursor.id);
    } else {
        state.inbox = [];
        state.inboxCursor = null;
        state.selectedInboxIds.clear();
        $("inbox-rows").replaceChildren(emptyRow("正在查询待办…", 6));
        $("inbox-count").textContent = "";
        $("more-inbox").hidden = true;
    }
    try {
        const page = await state.request("/api/discrepancies/inbox?" + query);
        state.inbox = append ? state.inbox.concat(page.items) : page.items;
        state.inboxCursor = page.nextCursor;
    } catch (error) {
        if (!append) $("inbox-rows").replaceChildren(emptyRow("查询未完成，可刷新待办重试。", 6));
        throw error;
    }
    const rows = state.inbox.map(item => tableRow([
        selectionBox(item, "inbox"),
        item.businessDate, caseLink(item), kinds[item.kind], amount(item, "internal"), amount(item, "channel")
    ]));
    $("inbox-rows").replaceChildren(...(rows.length ? rows : [emptyRow("暂无" + waiting + "差错。", 6)]));
    $("inbox-count").textContent = "已显示 " + rows.length + " 条";
    $("more-inbox").hidden = state.inboxCursor == null;
    updateBulkBar("inbox");
}

function renderHistory() {
    const rows = state.history.map(batch => tableRow([
        batch.businessDate, statusText(batch.status, batchStatus[batch.status]),
        batch.status === "SUCCEEDED" ? batch.differenceCount : "—", batch.attemptCount,
        rowButton("打开批次", () => operate(() => selectDate(batch.businessDate)))
    ]));
    $("history-rows").replaceChildren(...(rows.length ? rows : [emptyRow("暂无历史批次。", 5)]));
    $("history-count").textContent = "已显示 " + rows.length + " 个批次";
    $("more-history").hidden = state.historyCursor == null;
}

async function loadHistory(append = false) {
    const query = new URLSearchParams({ limit: "15" });
    if (state.historyStatus) query.set("status", state.historyStatus);
    if (append) query.set("before", state.historyCursor);
    const page = await state.request("/api/batches?" + query);
    state.history = append ? state.history.concat(page.items) : page.items;
    state.historyCursor = page.nextBefore;
    renderHistory();
}

async function selectDate(date) {
    state.date = date;
    $("date-form").elements.date.value = date;
    for (const id of ["internal-form", "channel-form"]) $(id).reset();
    $("filters").reset();
    state.filters = new URLSearchParams();
    showView("workspace");
    await loadBatch();
}

function renderCase() {
    const { discrepancy, audit } = state.detail;
    $("dialog-heading").textContent = discrepancy.transactionId;
    $("case-date").textContent = discrepancy.businessDate;
    const summary = [
        ["差错类型", kinds[discrepancy.kind]],
        ["状态", statusText(discrepancy.status, caseStatus[discrepancy.status])],
        ["内部金额", amount(discrepancy, "internal")], ["渠道金额", amount(discrepancy, "channel")]
    ];
    $("case-summary").replaceChildren(...summary.map(([name, value]) => {
        const item = element("div");
        const definition = element("dd");
        definition.append(value);
        item.append(element("dt", name), definition);
        return item;
    }));
    $("audit-empty").hidden = audit.length > 0;
    $("audit-list").replaceChildren(...audit.map(event => {
        const entry = element("li");
        const time = element("time", timeFormat.format(new Date(event.occurredAt)));
        time.dateTime = event.occurredAt;
        const author = element("span");
        author.append(event.actor + " · ", time);
        const meta = element("div", null, "audit-meta");
        meta.append(element("strong", caseStatus[event.fromStatus] + " → " + caseStatus[event.toStatus]),
            author);
        entry.append(meta, element("p", event.note));
        return entry;
    }));

    const canSubmit = isOperator() && discrepancy.status === "OPEN";
    const canReview = !isOperator() && discrepancy.status === "IN_REVIEW";
    $("submit-case").hidden = !canSubmit;
    $("review-case").hidden = !canReview;
    $("return-case").hidden = !canReview;
    $("case-form").hidden = !canSubmit && !canReview;
}

async function showCase(id) {
    state.detail = await state.request("/api/discrepancies/" + id);
    $("case-form").reset();
    message("case-error", "");
    renderCase();
    const dialog = $("case-dialog");
    dialog.dataset.caseId = id;
    dialog.showModal();
}

function registerUpload(id, source) {
    $(id).addEventListener("submit", event => {
        event.preventDefault();
        const fileData = new FormData(event.currentTarget);
        const form = event.currentTarget;
        operate(async () => {
            const result = await state.request(datePath() + "/imports/" + source, { method: "POST", body: fileData });
            form.reset();
            await loadBatch();
            message("notification", result.duplicate ? "该账单已导入，已返回原回执。" : "账单导入成功。");
        });
    });
}

function registerBulkControls(scope) {
    const selected = () => (scope === "workspace" ? state.selectedWorkspaceIds : state.selectedInboxIds);
    const items = () => (scope === "workspace" ? state.cases : state.inbox);
    const bar = $(scope + "-bulk-bar");
    const selectAll = $(scope + "-select-all");

    selectAll.addEventListener("change", () => {
        const set = selected();
        const eligible = items().filter(isEligibleForRole);
        let truncated = false;
        if (selectAll.checked) {
            for (const item of eligible) {
                if (set.size >= MAX_BULK_SELECTION) {
                    truncated = true;
                    break;
                }
                set.add(item.id);
            }
        } else {
            for (const item of eligible) set.delete(item.id);
        }
        const rows = $(scope === "workspace" ? "case-rows" : "inbox-rows");
        const checkboxes = rows.querySelectorAll(".row-checkbox:not(:disabled)");
        let index = 0;
        for (const item of eligible) {
            if (checkboxes[index]) checkboxes[index].checked = set.has(item.id);
            index++;
        }
        if (truncated) {
            message("notification", "单次批量处理上限为 " + MAX_BULK_SELECTION + " 条，已自动选中前 " + MAX_BULK_SELECTION + " 条可操作差错。");
        }
        updateBulkBar(scope);
    });

    $(scope + "-bulk-clear").addEventListener("click", () => {
        selected().clear();
        bar.reset();
        const rows = $(scope === "workspace" ? "case-rows" : "inbox-rows");
        for (const checkbox of rows.querySelectorAll(".row-checkbox")) checkbox.checked = false;
        updateBulkBar(scope);
    });

    bar.addEventListener("submit", event => {
        event.preventDefault();
        const action = event.submitter?.value;
        if (!action) return;
        const ids = Array.from(selected());
        const note = bar.elements.note.value.trim();
        if (!ids.length) return;
        if (ids.length > MAX_BULK_SELECTION) {
            message("notification", "单次批量处理最多支持 " + MAX_BULK_SELECTION + " 条差错，当前已选 " + ids.length + " 条，请减少选择后重试。", true);
            return;
        }
        if (!note) {
            message("notification", "请填写统一处理说明。", true);
            return;
        }
        operate(async () => {
            const result = await state.request("/api/discrepancies/bulk/" + action, {
                method: "POST",
                body: { ids, note }
            });
            bar.reset();
            selected().clear();
            if (scope === "inbox") {
                await loadInbox();
            } else {
                await Promise.all([loadCases(), loadSummary()]);
            }
            await refreshInboxBadge();
            const label = action === "submit" ? "批量提交复核" : action === "review" ? "批量复核关闭" : "批量退回经办";
            message("notification", label + "成功，共处理 " + result.processedCount + " 条差错。");
        });
    });
}

async function enterConsole(session) {
    state.request = request;
    state.session = session;
    $("account-name").textContent = session.username;
    $("account-role").textContent = isOperator() ? "经办员" : "复核员";
    $("login").hidden = true;
    $("console").hidden = false;
    try {
        await Promise.all([selectDate(state.date), refreshInboxBadge()]);
    } catch (error) {
        message("notification", "工作台加载失败，请重新查询批次。", true);
    }
}

const loginForm = $("login-form");
const loginButton = loginForm.querySelector("button");

loginForm.addEventListener("submit", event => {
    event.preventDefault();
    if (loginButton.disabled) return;
    loginButton.disabled = true;
    const body = new URLSearchParams(new FormData(loginForm));
    loginForm.elements.password.value = "";
    operate(async () => {
        await request("/api/login", { method: "POST", body });
        await enterConsole(await request("/api/session"));
    }, "login-error").finally(() => {
        loginButton.disabled = false;
        if (state.session) $("workspace-tab").focus();
    });
});

$("signout").addEventListener("click", () => operate(async () => {
    await request("/api/logout", { method: "POST" });
    signOut();
}));
$("workspace-tab").addEventListener("click", () => { if (!state.busy) showView("workspace"); });
$("inbox-tab").addEventListener("click", () => operate(async () => {
    showView("inbox");
    await Promise.all([loadInbox(), refreshInboxBadge()]);
}));
$("history-tab").addEventListener("click", () => operate(async () => {
    showView("history");
    await loadHistory();
}));
$("refresh-history").addEventListener("click", () => operate(() => loadHistory()));
$("history-status-filter").addEventListener("change", event => {
    state.historyStatus = event.currentTarget.value;
    operate(() => loadHistory());
});
$("refresh-inbox").addEventListener("click", () => operate(async () => {
    await Promise.all([loadInbox(), refreshInboxBadge()]);
}));
$("more-inbox").addEventListener("click", () => operate(() => loadInbox(true)));
$("more-history").addEventListener("click", () => operate(() => loadHistory(true)));
$("more-cases").addEventListener("click", () => operate(() => loadCases(true)));
$("date-form").addEventListener("submit", event => {
    event.preventDefault();
    const date = event.currentTarget.elements.date.value;
    operate(() => selectDate(date));
});

registerUpload("internal-form", "INTERNAL");
registerUpload("channel-form", "CHANNEL");
registerBulkControls("workspace");
registerBulkControls("inbox");

$("run").addEventListener("click", () => operate(async () => {
    const batch = await state.request(datePath() + "/run", { method: "POST" });
    await Promise.all([loadBatch(), refreshInboxBadge()]);
    if (batch.status === "FAILED") message("notification", "对账失败，差错写入已回滚。可重新执行。", true);
    else message("notification", "对账完成，共发现 " + batch.differenceCount + " 条差错。");
}));

$("filters").addEventListener("submit", event => {
    event.preventDefault();
    const filters = new FormData(event.currentTarget);
    operate(async () => {
        state.filters = new URLSearchParams();
        for (const [name, value] of filters) {
            if (value.trim()) state.filters.set(name, value.trim());
        }
        await loadCases();
        renderSummary();
    });
});
$("filters").addEventListener("reset", () => {
    if (state.busy) return;
    operate(async () => {
        state.filters = new URLSearchParams();
        await loadCases();
        renderSummary();
    });
});
$("inbox-filters").addEventListener("submit", event => {
    event.preventDefault();
    const filters = new FormData(event.currentTarget);
    operate(async () => {
        state.inboxFilters = new URLSearchParams();
        for (const [name, value] of filters) {
            if (value.trim()) state.inboxFilters.set(name, value.trim());
        }
        await loadInbox();
    });
});
$("inbox-filters").addEventListener("reset", () => {
    if (state.busy) return;
    operate(async () => {
        state.inboxFilters = new URLSearchParams();
        await loadInbox();
    });
});
$("export").addEventListener("click", () => operate(async () => {
    const csv = await state.request(datePath() + "/discrepancies/export?" + state.filters, { download: true });
    const url = URL.createObjectURL(csv);
    const link = element("a");
    link.href = url;
    link.download = "discrepancies-" + state.date + ".csv";
    link.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}));
$("case-form").addEventListener("submit", event => {
    event.preventDefault();
    const action = event.submitter?.value;
    if (!action) return;
    const form = event.currentTarget;
    const note = form.elements.note.value.trim();
    if (!note) {
        message("case-error", "请填写处理说明。", true);
        return;
    }
    operate(async () => {
        state.detail = await state.request("/api/discrepancies/" + state.detail.discrepancy.id + "/" + action,
            { method: "POST", body: { note } });
        form.reset();
        renderCase();
        if (state.view === "inbox") {
            await Promise.all([loadInbox(), refreshInboxBadge()]);
        } else {
            await Promise.all([loadCases(), loadSummary(), refreshInboxBadge()]);
        }
    }, "case-error");
});
$("case-dialog").addEventListener("close", event => {
    const id = event.currentTarget.dataset.caseId;
    state.detail = null;
    $("case-form").reset();
    message("case-error", "");
    if (state.session) {
        const rows = $(state.view === "inbox" ? "inbox-rows" : "case-rows");
        const trigger = rows.querySelector('[data-case-id="' + CSS.escape(id) + '"]');
        (trigger ?? rows.closest(".table-scroll")).focus();
    }
});

loginButton.disabled = true;
operate(async () => {
    try {
        await enterConsole(await request("/api/session"));
    } catch (error) {
        if (!(error instanceof RequestError && error.status === 401)) throw error;
    }
}, "login-error").finally(() => { loginButton.disabled = false; });
