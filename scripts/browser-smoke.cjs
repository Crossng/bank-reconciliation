const assert = require("node:assert/strict");
const { createHash, X509Certificate } = require("node:crypto");
const fs = require("node:fs/promises");
const path = require("node:path");
const { chromium } = require("playwright");

const baseUrl = process.env.APP_URL ?? "http://127.0.0.1:8080";
const operator = process.env.SMOKE_OPERATOR_USERNAME ?? "operator";
const reviewer = process.env.SMOKE_REVIEWER_USERNAME ?? "reviewer";
const date = process.env.SMOKE_DATE ?? new Date(Date.UTC(7000, 0, 1)
    + Math.floor(Math.random() * 300000) * 86400000).toISOString().slice(0, 10);

async function verifyWorkbench() {
    for (const name of ["OPERATOR_PASSWORD", "REVIEWER_PASSWORD"]) {
        assert.ok(process.env[name], "Set " + name + " to the running application's password");
    }

    const browser = await chromium.launch({
        channel: process.env.BROWSER_CHANNEL,
        args: await localCertificateArguments()
    });
    try {
        const page = await browser.newPage({ viewport: { width: 1440, height: 980 } });
        page.setDefaultTimeout(12_000);
        const pageErrors = [];
        page.on("pageerror", error => pageErrors.push(error.message));
        await page.goto(baseUrl);
        const login = (role, password) => loginAs(page, role, password);

        await login(operator, "deliberately-invalid-" + Date.now());
        await page.getByRole("alert").filter({ hasText: "账号或密码错误" }).waitFor();
        await login(operator, process.env.OPERATOR_PASSWORD);
        await selectDate(page, date);
        const cookies = await page.context().cookies(baseUrl);
        const sessionCookie = cookies.find(cookie => cookie.name === "RECON_SESSION");
        assert.ok(sessionCookie?.httpOnly);
        assert.equal(sessionCookie.sameSite, "Lax");
        if (new URL(baseUrl).protocol === "https:") assert.equal(sessionCookie.secure, true);
        await page.reload();
        await selectDate(page, date);
        assert.equal(await page.getByRole("button", { name: "执行对账" }).isDisabled(), true);

        await upload(page, "内部交易流水 CSV", "internal.csv", "导入流水");
        await upload(page, "渠道账单 CSV", "channel.csv", "导入账单");
        await upload(page, "内部交易流水 CSV", "internal.csv", "导入流水", "已返回原回执");
        await upload(page, "渠道账单 CSV", "internal.csv", "导入账单",
            "新增 1 笔、缺少 1 笔、金额或币种变更 2 笔。已保留原账单");
        await upload(page, "渠道账单 CSV", "channel.csv", "导入账单", "已返回原回执");
        await page.route("**/api/batches/" + date + "/run", route => route.abort("failed"), { times: 1 });
        await page.getByRole("button", { name: "执行对账" }).click();
        await page.locator("#notification").filter({ hasText: "恢复后请先查询当前状态" }).waitFor();
        await selectDate(page, date);
        await page.getByRole("button", { name: "执行对账" }).click();
        await page.locator("#notification").filter({ hasText: "共发现 4 条差错" }).waitFor();
        assert.equal(await page.locator("#case-rows tr").count(), 4);

        await page.getByLabel("交易号", { exact: true }).fill("TX-002");
        await page.getByRole("button", { name: "筛选", exact: true }).click();
        await page.locator("#case-count").filter({ hasText: "已显示 1 条" }).waitFor();
        const downloading = page.waitForEvent("download");
        await page.getByRole("button", { name: "导出 CSV" }).click();
        const download = await downloading;
        assert.equal(download.suggestedFilename(), "discrepancies-" + date + ".csv");
        const csv = await fs.readFile(await download.path(), "utf8");
        assert.match(csv, /TX-002,AMOUNT_MISMATCH,52\.10,CNY,52\.09,CNY,OPEN/);
        assert.doesNotMatch(csv, /TX-005/);

        await openCase(page);
        await act(page, "提交复核", "已核对渠道账单，准备提交复核", 1);
        assert.match(await page.locator("#case-summary").innerText(), /待复核/);
        await closeAndSignOut(page);

        await login(reviewer, process.env.REVIEWER_PASSWORD);
        await selectDate(page, date === "2000-01-01" ? "2000-01-02" : "2000-01-01");
        assert.equal(await page.getByRole("button", { name: "导入账单" }).isVisible(), false);
        await openInboxCase(page);
        await act(page, "退回经办", "补充金额差异说明", 2);
        assert.match(await page.locator("#case-summary").innerText(), /待处理/);
        await inboxCase(page).waitFor({ state: "detached" });
        await closeAndSignOut(page);

        await login(operator, process.env.OPERATOR_PASSWORD);
        await openInboxCase(page);
        await act(page, "提交复核", "已补充说明，差额为 0.01 CNY", 3);
        await inboxCase(page).waitFor({ state: "detached" });
        await closeAndSignOut(page);

        await login(reviewer, process.env.REVIEWER_PASSWORD);
        await openInboxCase(page);
        await act(page, "复核关闭", "金额差异已核对，确认关闭", 4);
        assert.match(await page.locator("#case-summary").innerText(), /已关闭/);
        await inboxCase(page).waitFor({ state: "detached" });
        await page.getByRole("dialog").getByRole("button", { name: "关闭", exact: true }).click();
        await page.getByRole("button", { name: "批次历史", exact: true }).click();
        await page.locator("#history-count").filter({ hasText: "已显示" }).waitFor();
        const historicalBatch = page.locator("#history-rows tr").filter({ hasText: date });
        const moreHistory = page.getByRole("button", { name: "加载更多", exact: true }).and(page.locator("#more-history"));
        while (await historicalBatch.count() === 0 && await moreHistory.isVisible()) {
            const previous = await page.locator("#history-count").innerText();
            await moreHistory.click();
            await page.waitForFunction(text => document.querySelector("#history-count").textContent !== text, previous);
        }
        await historicalBatch.getByRole("button", { name: "打开批次" }).click();
        await page.locator("#case-count").filter({ hasText: "已显示 4 条" }).waitFor();
        assert.equal(await page.locator("#batch-status").innerText(), "已完成");
        assert.equal(await page.locator("#attempt-count").innerText(), "1");

        if (process.env.SMOKE_SCREENSHOT) {
            await page.screenshot({ path: process.env.SMOKE_SCREENSHOT, fullPage: true });
        }
        await page.setViewportSize({ width: 390, height: 844 });
        assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true);
        const detailTable = page.getByRole("region", { name: "差错明细表" });
        assert.equal(await detailTable.evaluate(region => region.scrollWidth <= region.clientWidth), true);
        await openCase(page);
        assert.match(await page.locator("#case-summary").innerText(), /已关闭/);
        await page.keyboard.press("Escape");
        await page.getByRole("dialog").waitFor({ state: "hidden" });
        await page.waitForFunction(() => document.activeElement?.textContent === "TX-002");
        assert.deepEqual(pageErrors, []);
        console.log("Browser acceptance passed for " + date + ": CSV import, replay, filters, export, cross-date inbox, return, review, audit and history.");
    } finally {
        await browser.close();
    }
}

async function loginAs(page, role, password) {
    await page.getByLabel("账号", { exact: true }).fill(role);
    await page.getByLabel("密码", { exact: true }).fill(password);
    await page.getByRole("button", { name: "登录", exact: true }).click();
}

async function selectDate(page, date) {
    await page.getByLabel("业务日期", { exact: true }).fill(date);
    await page.getByRole("button", { name: "查询批次" }).click();
    await page.waitForFunction(() => !document.querySelector("#date-form input").disabled);
}

async function upload(page, input, file, button, result = "账单导入成功") {
    await page.getByLabel(input).setInputFiles(path.join(__dirname, "..", "examples", file));
    await page.getByRole("button", { name: button, exact: true }).click();
    await page.locator("#notification").filter({ hasText: result }).waitFor();
}

async function openCase(page) {
    const row = page.locator("#case-rows tr").filter({ hasText: "TX-002" });
    await row.getByRole("button", { name: "查看详情" }).click();
    await page.getByRole("dialog").getByRole("heading", { name: "TX-002" }).waitFor();
}

function inboxCase(page) {
    return page.locator("#inbox-rows tr").filter({ hasText: date })
        .getByRole("button", { name: "查看详情 TX-002", exact: true, includeHidden: true });
}

async function openInboxCase(page) {
    await page.getByRole("button", { name: "待办差错", exact: true }).click();
    const count = page.locator("#inbox-count");
    await count.filter({ hasText: "已显示" }).waitFor();
    const link = inboxCase(page);
    const more = page.locator("#more-inbox");
    while (await link.count() === 0 && await more.isVisible()) {
        const previous = await count.innerText();
        await more.click();
        await page.waitForFunction(text => document.querySelector("#inbox-count").textContent !== text, previous);
    }
    await link.click();
    const dialog = page.getByRole("dialog");
    await dialog.getByRole("heading", { name: "TX-002" }).waitFor();
    assert.equal(await dialog.locator("#case-date").innerText(), date);
}

async function act(page, action, note, eventCount) {
    await page.getByLabel("处理说明").fill(note);
    await page.getByRole("button", { name: action, exact: true }).click();
    await page.locator("#audit-list li").nth(eventCount - 1).waitFor();
    assert.equal(await page.locator("#audit-list li").count(), eventCount);
}

async function closeAndSignOut(page) {
    await page.getByRole("dialog").getByRole("button", { name: "关闭", exact: true }).click();
    await page.getByRole("button", { name: "退出", exact: true }).click();
    await page.getByRole("heading", { name: "登录工作台" }).waitFor();
    assert.equal(await page.evaluate(async () => (await fetch("/api/session")).status), 401);
}

async function localCertificateArguments() {
    const certificate = process.env.SMOKE_LOCAL_CERT;
    if (!certificate) return [];
    assert.ok(["127.0.0.1", "localhost"].includes(new URL(baseUrl).hostname));
    const key = new X509Certificate(await fs.readFile(certificate)).publicKey.export({ type: "spki", format: "der" });
    const pin = createHash("sha256").update(key).digest("base64");
    return ["--ignore-certificate-errors-spki-list=" + pin];
}

verifyWorkbench().catch(error => {
    console.error(error);
    process.exitCode = 1;
});
