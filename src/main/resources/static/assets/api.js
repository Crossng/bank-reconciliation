const serviceUnavailable = "服务暂时不可用。恢复后请先查询当前状态，再重试操作。";

const errorMessages = {
    BATCH_NOT_FOUND: "所选日期还没有账单。",
    STATEMENT_CONFLICT: "该日期已导入不同内容的账单，请核对业务日期和文件。",
    STATEMENTS_INCOMPLETE: "请先导入两份账单。",
    BATCH_SEALED: "批次已开始对账，不能再添加账单。",
    INVALID_TRANSITION: "差错状态已变化，请刷新详情后再操作。",
    SELF_REVIEW_DENIED: "提交人不能复核自己的差错。",
    DISCREPANCY_NOT_FOUND: "这条差错已无法访问。",
    INVALID_DATE: "请输入 1000 至 9999 年之间的有效业务日期。",
    INVALID_BULK_IDS: "请选择 1 至 100 条有效差错记录。",
    INVALID_INPUT: "请检查填写的参数和内容格式。",
    FILE_TOO_LARGE: "CSV 文件大小不能超过 2 MB。",
    DATABASE_UNAVAILABLE: serviceUnavailable
};

export class RequestError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}

export function createClient() {
    async function request(path, options = {}) {
        const headers = new Headers({
            "X-Requested-With": "XMLHttpRequest"
        });
        if (options.method === "POST") {
            const csrf = await request("/api/csrf");
            headers.set(csrf.headerName, csrf.token);
        }
        let body = options.body;
        if (body && !(body instanceof FormData) && !(body instanceof URLSearchParams)) {
            headers.set("Content-Type", "application/json");
            body = JSON.stringify(body);
        }
        const response = await fetch(path, { method: options.method, headers, body, cache: "no-store" })
            .catch(() => { throw new RequestError(0, serviceUnavailable); });
        if (!response.ok) {
            const info = await response.json().catch(() => ({}));
            if (info.code === "STATEMENT_CONFLICT" && info.differences) {
                const { added, missing, changed } = info.differences;
                throw new RequestError(response.status,
                    `与原账单相比，本次文件新增 ${added} 笔、缺少 ${missing} 笔、金额或币种变更 ${changed} 笔。已保留原账单，请核对业务日期和文件。`);
            }
            const message = errorMessages[info.code] ?? info.detail ?? fallback(response.status);
            throw new RequestError(response.status, message);
        }
        if (response.status === 204) return undefined;
        return options.download ? response.blob() : response.json();
    }
    return request;
}

function fallback(status) {
    if (status === 401) return "账号或密码错误，请重新登录。";
    if (status === 403) return "操作被拒绝，请核对角色权限后重试。";
    if (status === 400) return "请检查填写的内容。";
    if (status === 404) return "找不到所选记录。";
    if (status === 413) return "CSV 文件大小不能超过 2 MB。";
    if (status === 429) return "登录请求过于频繁，请稍后再试。";
    if (status === 502 || status === 503 || status === 504) return serviceUnavailable;
    return "请求失败（" + status + "），请稍后重试。";
}
