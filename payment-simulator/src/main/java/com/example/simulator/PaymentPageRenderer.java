package com.example.simulator;

import java.net.URI;
import java.text.NumberFormat;
import java.util.Locale;

import com.example.simulator.SimulatorModels.GatewayStatus;
import com.example.simulator.SimulatorModels.PaymentRecord;

public final class PaymentPageRenderer {
    private PaymentPageRenderer() {
    }

    public static String renderPaymentPage(PaymentRecord payment, String notice, URI frontendReturnBaseUrl) {
        String amountFormatted = NumberFormat.getIntegerInstance(Locale.US).format(payment.amountVnd) + " VND";
        StringBuilder actions = new StringBuilder();
        if (payment.status == GatewayStatus.PENDING) {
            actions.append("""
                    <form method="post" action="/pay/%s/confirm" class="actions">
                        <button type="submit" name="action" value="SUCCESS" class="btn btn-primary">
                            Xác nhận thanh toán (SUCCESS)
                        </button>
                        <button type="submit" name="action" value="FAILED" class="btn btn-danger-outline">
                            Từ chối thanh toán (FAILED)
                        </button>
                    </form>
                    """.formatted(escape(payment.token)));
        } else {
            String badgeClass = payment.status == GatewayStatus.SUCCESS ? "status-success" : "status-failed";
            String resultTitle = payment.status == GatewayStatus.SUCCESS
                    ? "Thanh toán giả lập thành công"
                    : "Thanh toán giả lập thất bại";
            String returnLinkHtml = "";
            if (frontendReturnBaseUrl != null && payment.checkoutSessionId != null) {
                String base = frontendReturnBaseUrl.toString();
                String target = base.endsWith("/") ? base + payment.checkoutSessionId : base + "/" + payment.checkoutSessionId;
                returnLinkHtml = """
                        <div class="return-wrap">
                            <a href="%s" data-return-link class="btn btn-dark btn-block">Quay về trang chi tiết phiên</a>
                        </div>
                        """.formatted(escape(target));
            }
            String errorRowHtml = payment.errorCode != null
                    ? "<div class=\"result-row\"><span>Mã lỗi</span><code>" + escape(payment.errorCode) + "</code></div>"
                    : "";
            actions.append("""
                    <div class="result-box %s">
                        <div class="result-head">
                            <strong>%s</strong>
                            <span class="pill %s">%s</span>
                        </div>
                        <div class="result-rows">
                            <div class="result-row">
                                <span>Trạng thái kết thúc</span>
                                <code>%s</code>
                            </div>
                            <div class="result-row">
                                <span>Mã giao dịch provider</span>
                                <code>%s</code>
                            </div>
                            <div class="result-row">
                                <span>Thời điểm hoàn tất</span>
                                <code>%s</code>
                            </div>
                            %s
                        </div>
                    </div>
                    %s
                    """.formatted(
                    badgeClass,
                    resultTitle,
                    statusPillClass(payment.status),
                    escape(payment.status.name()),
                    escape(payment.status.name()),
                    escape(payment.providerTransactionId),
                    escape(String.valueOf(payment.completedAt)),
                    errorRowHtml,
                    returnLinkHtml
            ));
        }

        String noticeHtml = notice == null || notice.isBlank()
                ? ""
                : "<div class=\"notice\">" + escape(notice) + "</div>";

        String statusPill = "<span class=\"pill %s\">%s</span>".formatted(
                statusPillClass(payment.status),
                escape(payment.status.name())
        );

        String card = """
                <div class="card">
                    <div class="card-top">
                        <span class="pill pill-hero">Giả lập — không phát sinh tiền thật</span>
                        %s
                    </div>
                    <h1>Xác nhận thanh toán</h1>
                    <p class="subtitle">Kiểm tra thông tin giao dịch bên dưới trước khi gửi kết quả giả lập về hệ thống <strong>sàn.</strong></p>

                    <div class="amount-box">
                        <span class="amount-label">Số tiền cần thanh toán</span>
                        <div class="amount">%s</div>
                    </div>

                    <div class="meta">
                        <div class="meta-row">
                            <span class="meta-label">Payment ID</span>
                            <code>%s</code>
                        </div>
                        <div class="meta-row">
                            <span class="meta-label">Checkout Session</span>
                            <code>%s</code>
                        </div>
                        <div class="meta-row">
                            <span class="meta-label">Trạng thái</span>
                            <code>%s</code>
                        </div>
                        <div class="meta-row">
                            <span class="meta-label">Hết hạn lúc</span>
                            <code>%s</code>
                        </div>
                    </div>
                    %s
                    %s
                </div>
                """.formatted(
                statusPill,
                escape(amountFormatted),
                escape(String.valueOf(payment.paymentId)),
                escape(String.valueOf(payment.checkoutSessionId)),
                escape(payment.status.name()),
                escape(String.valueOf(payment.expiresAt)),
                noticeHtml,
                actions.toString()
        );

        return renderShell("Cổng thanh toán giả lập — sàn.", frontendReturnBaseUrl, card);
    }

    public static String renderNotFound() {
        String card = """
                <div class="card card-empty">
                    <div class="card-top">
                        <span class="pill pill-hero">Giả lập — không phát sinh tiền thật</span>
                        <span class="pill pill-muted">404</span>
                    </div>
                    <h1>Không tìm thấy phiên thanh toán giả lập</h1>
                    <p class="subtitle">Liên kết thanh toán không tồn tại, đã hết hạn hoặc phiên giao dịch đã bị đóng.</p>
                    <div class="return-wrap">
                        <a href="__HOME_URL__" data-return-link class="btn btn-dark">Quay về trang chủ sàn.</a>
                    </div>
                </div>
                """;
        return renderShell("Không tìm thấy giao dịch — sàn.", null, card);
    }

    public static String renderNotFound(URI frontendReturnBaseUrl) {
        String card = """
                <div class="card card-empty">
                    <div class="card-top">
                        <span class="pill pill-hero">Giả lập — không phát sinh tiền thật</span>
                        <span class="pill pill-muted">404</span>
                    </div>
                    <h1>Không tìm thấy phiên thanh toán giả lập</h1>
                    <p class="subtitle">Liên kết thanh toán không tồn tại, đã hết hạn hoặc phiên giao dịch đã bị đóng.</p>
                    <div class="return-wrap">
                        <a href="__HOME_URL__" data-return-link class="btn btn-dark">Quay về trang chủ sàn.</a>
                    </div>
                </div>
                """;
        return renderShell("Không tìm thấy giao dịch — sàn.", frontendReturnBaseUrl, card);
    }

    private static String renderShell(String title, URI frontendReturnBaseUrl, String content) {
        String homeUrl = frontendOrigin(frontendReturnBaseUrl);
        return """
                <!DOCTYPE html>
                <html lang="vi">
                <head>
                    <meta charset="UTF-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1.0">
                    <title>__TITLE__</title>
                    <link rel="preconnect" href="https://fonts.googleapis.com">
                    <link rel="preconnect" href="https://fonts.gstatic.com" crossorigin>
                    <link href="https://fonts.googleapis.com/css2?family=Be+Vietnam+Pro:wght@400;500;600;700&display=swap" rel="stylesheet">
                    <link rel="icon" type="image/svg+xml" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24'%3E%3Crect width='24' height='24' rx='6' fill='%2318181b'/%3E%3Ctext x='12' y='17' text-anchor='middle' font-family='sans-serif' font-weight='700' font-size='14' fill='%23e2f684'%3Es%3C/text%3E%3C/svg%3E">
                    <script>
                        (() => {
                            try {
                                const params = new URLSearchParams(window.location.search);
                                const urlTheme = params.get('theme');
                                if (urlTheme === 'dark' || urlTheme === 'light') {
                                    localStorage.setItem('san:theme', urlTheme);
                                    params.delete('theme');
                                    const qs = params.toString();
                                    const cleanUrl = window.location.pathname + (qs ? '?' + qs : '') + window.location.hash;
                                    window.history.replaceState(null, '', cleanUrl);
                                }
                                const saved = localStorage.getItem('san:theme');
                                const prefersDark = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches;
                                const isDark = saved === 'dark' || (saved !== 'light' && prefersDark);
                                document.documentElement.classList.toggle('dark', isDark);
                                document.documentElement.style.colorScheme = isDark ? 'dark' : 'light';
                            } catch (e) {
                                // Ignore storage access errors.
                            }
                        })();
                    </script>
                    <style>
                        :root {
                            color-scheme: light;
                            --bg: #f8f8fa;
                            --surface: #ffffff;
                            --nav-bg: rgba(255, 255, 255, 0.95);
                            --footer-bg: #f7f7f9;
                            --soft: #f4f4f6;
                            --soft-2: #eaeaef;
                            --line: #ececf0;
                            --line-strong: #d4d4dc;
                            --text: #18181b;
                            --text-2: #4b4b55;
                            --text-3: #686873;
                            --hero: #e2f684;
                            --hero-soft: #f4f8e2;
                            --hero-border: #dce5b8;
                            --hero-pill-text: #18181b;
                            --accent: #0f766e;
                            --accent-dark: #115e59;
                            --btn-primary-bg: #0f766e;
                            --btn-primary-hover: #115e59;
                            --btn-dark-bg: #1d1d1f;
                            --btn-dark-hover: #323236;
                            --btn-dark-text: #ffffff;
                            --success: #166534;
                            --success-soft: #e6f4ea;
                            --success-border: #b7e4c7;
                            --warn: #a16207;
                            --warn-soft: #fef7e6;
                            --danger: #dc2626;
                            --danger-soft: #fef2f2;
                            --danger-border: #fecaca;
                            --danger-hover-border: #fca5a5;
                            --info: #1d4ed8;
                            --info-soft: #eff6ff;
                            --info-border: #dbeafe;
                            --status-code-bg: rgba(255, 255, 255, 0.72);
                            --card-shadow: 0 1px 2px rgba(24, 24, 27, 0.04);
                        }
                        .dark {
                            color-scheme: dark;
                            --bg: #0f0f12;
                            --surface: #18181c;
                            --nav-bg: rgba(24, 24, 28, 0.92);
                            --footer-bg: #0f0f12;
                            --soft: #222228;
                            --soft-2: #2c2c34;
                            --line: #2a2a32;
                            --line-strong: #3c3c47;
                            --text: #f4f4f6;
                            --text-2: #b8b8c4;
                            --text-3: #8e8e9c;
                            --hero: #d6ec72;
                            --hero-soft: #1d2214;
                            --hero-border: #333e1f;
                            --hero-pill-text: #d6ec72;
                            --accent: #2dd4bf;
                            --accent-dark: #5eead4;
                            --btn-primary-bg: #0d9488;
                            --btn-primary-hover: #0f766e;
                            --btn-dark-bg: #f4f4f6;
                            --btn-dark-hover: #e4e4e8;
                            --btn-dark-text: #18181b;
                            --success: #4ade80;
                            --success-soft: #12261a;
                            --success-border: #1e462d;
                            --warn: #fbbf24;
                            --warn-soft: #292111;
                            --danger: #f87171;
                            --danger-soft: #2b1517;
                            --danger-border: #5c2327;
                            --danger-hover-border: #7f1d1d;
                            --info: #60a5fa;
                            --info-soft: #132036;
                            --info-border: #1e3a5f;
                            --status-code-bg: rgba(0, 0, 0, 0.28);
                            --card-shadow: 0 12px 28px rgba(0, 0, 0, 0.45);
                        }
                        * { box-sizing: border-box; }
                        body {
                            margin: 0;
                            min-height: 100vh;
                            display: flex;
                            flex-direction: column;
                            font-family: 'Be Vietnam Pro', ui-sans-serif, system-ui, -apple-system, sans-serif;
                            background: var(--bg);
                            color: var(--text);
                            -webkit-font-smoothing: antialiased;
                            transition: background-color 0.18s ease, color 0.18s ease;
                        }
                        .navbar {
                            position: sticky;
                            top: 0;
                            z-index: 20;
                            background: var(--nav-bg);
                            backdrop-filter: blur(8px);
                            border-bottom: 1px solid var(--line);
                        }
                        .nav-inner {
                            max-width: 1280px;
                            margin: 0 auto;
                            height: 56px;
                            padding: 0 24px;
                            display: flex;
                            align-items: center;
                            justify-content: space-between;
                            gap: 16px;
                        }
                        .brand {
                            display: inline-flex;
                            align-items: center;
                            gap: 8px;
                            text-decoration: none;
                            color: var(--text);
                            font-size: 19px;
                            font-weight: 700;
                            letter-spacing: -0.025em;
                            line-height: 1;
                        }
                        .brand-mark {
                            width: 24px;
                            height: 24px;
                            border-radius: 6px;
                            background: #18181b;
                            color: var(--hero);
                            border: 1px solid rgba(255, 255, 255, 0.08);
                            display: inline-flex;
                            align-items: center;
                            justify-content: center;
                            font-size: 13px;
                            font-weight: 700;
                            line-height: 1;
                        }
                        .nav-right {
                            display: inline-flex;
                            align-items: center;
                            gap: 10px;
                        }
                        .nav-sub {
                            display: inline-flex;
                            align-items: center;
                            gap: 8px;
                            color: var(--text-3);
                            font-size: 13px;
                            font-weight: 500;
                        }
                        .theme-toggle {
                            width: 36px;
                            height: 36px;
                            border-radius: 999px;
                            border: none;
                            background: transparent;
                            color: var(--text-2);
                            display: inline-flex;
                            align-items: center;
                            justify-content: center;
                            cursor: pointer;
                            transition: background-color 0.18s ease, color 0.18s ease;
                        }
                        .theme-toggle:hover {
                            background: var(--soft);
                            color: var(--text);
                        }
                        .theme-toggle:focus-visible {
                            outline: 2px solid var(--accent);
                            outline-offset: 2px;
                        }
                        .theme-toggle .icon-sun { display: none; }
                        .theme-toggle .icon-moon { display: block; }
                        .dark .theme-toggle .icon-sun { display: block; }
                        .dark .theme-toggle .icon-moon { display: none; }
                        .main {
                            flex: 1;
                            display: flex;
                            align-items: flex-start;
                            justify-content: center;
                            padding: 36px 16px 48px;
                        }
                        .card {
                            width: 100%;
                            max-width: 560px;
                            background: var(--surface);
                            border: 1px solid var(--line);
                            border-radius: 16px;
                            padding: 28px;
                            box-shadow: var(--card-shadow);
                        }
                        .card-top {
                            display: flex;
                            align-items: center;
                            justify-content: space-between;
                            gap: 10px;
                            flex-wrap: wrap;
                            margin-bottom: 16px;
                        }
                        .pill {
                            display: inline-flex;
                            align-items: center;
                            border-radius: 999px;
                            padding: 4px 10px;
                            font-size: 12px;
                            font-weight: 600;
                            line-height: 1.3;
                        }
                        .pill-hero {
                            background: var(--hero-soft);
                            border: 1px solid var(--hero-border);
                            color: var(--hero-pill-text);
                        }
                        .pill-pending {
                            background: var(--warn-soft);
                            color: var(--warn);
                        }
                        .pill-success {
                            background: var(--success-soft);
                            color: var(--success);
                        }
                        .pill-failed {
                            background: var(--danger-soft);
                            color: var(--danger);
                        }
                        .pill-muted {
                            background: var(--soft);
                            color: var(--text-2);
                        }
                        h1 {
                            font-size: 24px;
                            line-height: 1.25;
                            letter-spacing: -0.02em;
                            font-weight: 700;
                            margin: 0 0 8px;
                        }
                        .subtitle {
                            margin: 0;
                            color: var(--text-2);
                            font-size: 14px;
                            line-height: 1.55;
                        }
                        .amount-box {
                            margin: 20px 0 18px;
                            background: var(--soft);
                            border: 1px solid var(--line);
                            border-radius: 12px;
                            padding: 16px 18px;
                        }
                        .amount-label {
                            display: block;
                            font-size: 12px;
                            font-weight: 500;
                            color: var(--text-3);
                            margin-bottom: 4px;
                        }
                        .amount {
                            font-size: 30px;
                            line-height: 1.2;
                            letter-spacing: -0.02em;
                            font-weight: 700;
                            font-variant-numeric: tabular-nums;
                            color: var(--text);
                        }
                        .meta {
                            border: 1px solid var(--line);
                            border-radius: 12px;
                            padding: 4px 16px;
                            background: var(--surface);
                        }
                        .meta-row {
                            display: flex;
                            align-items: center;
                            justify-content: space-between;
                            gap: 16px;
                            padding: 10px 0;
                            border-bottom: 1px solid var(--line);
                            font-size: 13px;
                        }
                        .meta-row:last-child {
                            border-bottom: none;
                        }
                        .meta-label {
                            color: var(--text-3);
                            font-weight: 500;
                            flex-shrink: 0;
                        }
                        code {
                            font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
                            font-size: 12px;
                            background: var(--soft);
                            color: var(--text);
                            padding: 2px 7px;
                            border-radius: 6px;
                            word-break: break-all;
                            text-align: right;
                        }
                        .notice {
                            margin-top: 16px;
                            padding: 12px 14px;
                            border-radius: 10px;
                            background: var(--info-soft);
                            border: 1px solid var(--info-border);
                            color: var(--info);
                            font-size: 13px;
                            line-height: 1.5;
                            font-weight: 500;
                        }
                        .actions {
                            display: flex;
                            gap: 10px;
                            margin-top: 22px;
                            flex-wrap: wrap;
                        }
                        .btn {
                            display: inline-flex;
                            align-items: center;
                            justify-content: center;
                            gap: 8px;
                            height: 44px;
                            padding: 0 18px;
                            border-radius: 8px;
                            font-family: inherit;
                            font-size: 14px;
                            font-weight: 600;
                            text-decoration: none;
                            cursor: pointer;
                            transition: background-color 0.18s ease, border-color 0.18s ease, opacity 0.18s ease;
                            flex: 1;
                            min-width: 190px;
                        }
                        .btn:active { opacity: 0.9; }
                        .btn-block { width: 100%; }
                        .btn-primary {
                            border: none;
                            background: var(--btn-primary-bg);
                            color: #ffffff;
                        }
                        .btn-primary:hover {
                            background: var(--btn-primary-hover);
                        }
                        .btn-danger-outline {
                            border: 1px solid var(--line-strong);
                            background: var(--surface);
                            color: var(--danger);
                        }
                        .btn-danger-outline:hover {
                            background: var(--danger-soft);
                            border-color: var(--danger-hover-border);
                        }
                        .btn-dark {
                            border: none;
                            background: var(--btn-dark-bg);
                            color: var(--btn-dark-text);
                        }
                        .btn-dark:hover {
                            background: var(--btn-dark-hover);
                        }
                        .return-wrap {
                            margin-top: 16px;
                        }
                        .result-box {
                            margin-top: 20px;
                            padding: 16px 18px;
                            border-radius: 12px;
                            font-size: 13px;
                        }
                        .result-head {
                            display: flex;
                            align-items: center;
                            justify-content: space-between;
                            gap: 8px;
                            margin-bottom: 12px;
                            font-size: 15px;
                        }
                        .result-rows {
                            display: flex;
                            flex-direction: column;
                            gap: 8px;
                        }
                        .result-row {
                            display: flex;
                            align-items: center;
                            justify-content: space-between;
                            gap: 12px;
                        }
                        .status-success {
                            background: var(--success-soft);
                            border: 1px solid var(--success-border);
                            color: var(--success);
                        }
                        .status-success code {
                            background: var(--status-code-bg);
                            color: var(--success);
                        }
                        .status-failed {
                            background: var(--danger-soft);
                            border: 1px solid var(--danger-border);
                            color: var(--danger);
                        }
                        .status-failed code {
                            background: var(--status-code-bg);
                            color: var(--danger);
                        }
                        .footer {
                            border-top: 1px solid var(--line);
                            background: var(--footer-bg);
                            padding: 18px 24px;
                            color: var(--text-3);
                            font-size: 13px;
                        }
                        .footer-inner {
                            max-width: 1280px;
                            margin: 0 auto;
                            display: flex;
                            align-items: center;
                            justify-content: space-between;
                            gap: 12px;
                            flex-wrap: wrap;
                        }
                        .footer-brand {
                            font-weight: 700;
                            color: var(--text);
                        }
                        .footer-note {
                            display: inline-flex;
                            align-items: center;
                            gap: 6px;
                        }
                        @media (max-width: 540px) {
                            .nav-inner { padding: 0 16px; }
                            .card { padding: 20px; border-radius: 14px; }
                            .amount { font-size: 26px; }
                            .meta-row, .result-row { flex-direction: column; align-items: flex-start; gap: 4px; }
                            code { text-align: left; }
                        }
                    </style>
                </head>
                <body>
                    <header class="navbar">
                        <div class="nav-inner">
                            <a href="__HOME_URL__" data-return-link class="brand" aria-label="sàn. — Trang chủ">
                                <span class="brand-mark" aria-hidden="true">s</span>
                                <span>sàn.</span>
                            </a>
                            <div class="nav-right">
                                <span class="nav-sub">Cổng thanh toán giả lập</span>
                                <button type="button" id="theme-toggle" class="theme-toggle" aria-label="Chuyển đổi giao diện sáng/tối" title="Chuyển đổi giao diện sáng/tối">
                                    <svg class="icon-sun" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                                        <path d="M12 12m-4 0a4 4 0 1 0 8 0a4 4 0 1 0 -8 0"></path>
                                        <path d="M3 12h1m8 -9v1m8 8h1m-9 8v1m-6.4 -15.4l.7 .7m12.1 -.7l-.7 .7m0 11.4l.7 .7m-12.1 -.7l-.7 .7"></path>
                                    </svg>
                                    <svg class="icon-moon" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                                        <path d="M12 3c.132 0 .263 0 .393 0a7.5 7.5 0 0 0 7.92 12.446a9 9 0 1 1 -8.313 -12.454z"></path>
                                    </svg>
                                </button>
                            </div>
                        </div>
                    </header>
                    <main class="main">
                        __CONTENT__
                    </main>
                    <footer class="footer">
                        <div class="footer-inner">
                            <span>&copy; 2026 <span class="footer-brand">sàn.</span></span>
                            <span class="footer-note">
                                <svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" aria-hidden="true">
                                    <circle cx="12" cy="12" r="9"></circle>
                                    <path d="M12 8h.01"></path>
                                    <path d="M11 12h1v4h1"></path>
                                </svg>
                                Mọi giao dịch trên sàn là giả lập, không thu tiền thật.
                            </span>
                        </div>
                    </footer>
                    <script>
                        (() => {
                            const btn = document.getElementById('theme-toggle');
                            const syncUi = (toggledByUser) => {
                                const isDark = document.documentElement.classList.contains('dark');
                                const label = isDark ? 'Chuyển sang giao diện sáng' : 'Chuyển sang giao diện tối';
                                if (btn) {
                                    btn.setAttribute('aria-label', label);
                                    btn.setAttribute('title', label);
                                }
                                if (toggledByUser) {
                                    const theme = isDark ? 'dark' : 'light';
                                    document.querySelectorAll('a[data-return-link]').forEach((el) => {
                                        try {
                                            const u = new URL(el.getAttribute('href'), window.location.origin);
                                            u.searchParams.set('theme', theme);
                                            el.setAttribute('href', u.toString());
                                        } catch (e) {
                                            // Ignore invalid URL.
                                        }
                                    });
                                }
                            };
                            syncUi(false);
                            if (btn) {
                                btn.addEventListener('click', () => {
                                    const nextDark = !document.documentElement.classList.contains('dark');
                                    document.documentElement.classList.toggle('dark', nextDark);
                                    document.documentElement.style.colorScheme = nextDark ? 'dark' : 'light';
                                    try {
                                        localStorage.setItem('san:theme', nextDark ? 'dark' : 'light');
                                    } catch (e) {
                                        // Ignore storage errors.
                                    }
                                    syncUi(true);
                                });
                            }
                        })();
                    </script>
                </body>
                </html>
                """
                .replace("__TITLE__", escape(title))
                .replace("__CONTENT__", content)
                .replace("__HOME_URL__", escape(homeUrl));
    }

    private static String frontendOrigin(URI frontendReturnBaseUrl) {
        if (frontendReturnBaseUrl == null || frontendReturnBaseUrl.getScheme() == null
                || frontendReturnBaseUrl.getAuthority() == null) {
            return "http://localhost:5173";
        }
        return frontendReturnBaseUrl.getScheme() + "://" + frontendReturnBaseUrl.getAuthority();
    }

    private static String statusPillClass(GatewayStatus status) {
        return switch (status) {
            case PENDING -> "pill-pending";
            case SUCCESS -> "pill-success";
            case FAILED -> "pill-failed";
        };
    }

    private static String escape(String input) {
        if (input == null) {
            return "";
        }
        return input
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
