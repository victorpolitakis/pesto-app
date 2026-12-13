"""Self-contained bilingual HTML install page for Pesto showcase mode."""

from __future__ import annotations

import html


def _format_size_mb(apk_size_bytes: int) -> str:
    size_mb = max(apk_size_bytes, 0) / (1024 * 1024)
    return f"{size_mb:.1f} MB"


def render_install_page(apk_size_bytes: int, apk_sha256: str) -> str:
    """Render a minimal, self-contained bilingual (EL/EN) APK install page."""
    size_text = html.escape(_format_size_mb(apk_size_bytes))
    clean_sha = html.escape(apk_sha256.strip())
    short_sha = html.escape(apk_sha256.strip()[:12])

    return f"""<!doctype html>
<html lang="el">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta
    http-equiv="Content-Security-Policy"
    content="default-src 'none'; style-src 'unsafe-inline'; img-src data:;"
  >
  <title>Pesto — Εγκατάσταση Demo / Demo Install</title>
  <style>
    :root {{
      --green: #2E7D32;
      --green-soft: #8FC574;
      --bg: #F4F6F1;
      --surface: #FFFFFF;
      --ink: #1B1F1A;
      --muted: #4E594C;
      --border: #D9E2D3;
      --warn-bg: #EEF6E8;
    }}
    * {{ box-sizing: border-box; }}
    body {{
      margin: 0;
      padding: 20px 14px 40px;
      background: var(--bg);
      color: var(--ink);
      font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
      line-height: 1.55;
    }}
    main {{
      max-width: 680px;
      margin: 0 auto;
    }}
    .hero, .card {{
      background: var(--surface);
      border: 1px solid var(--border);
      border-radius: 16px;
      padding: 20px;
      margin-bottom: 16px;
    }}
    .hero {{
      border-top: 5px solid var(--green);
    }}
    .top-bar {{
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 12px;
      flex-wrap: wrap;
      margin-bottom: 8px;
    }}
    .brand {{
      display: inline-flex;
      align-items: center;
      gap: 10px;
      font-size: 1.45rem;
      font-weight: 700;
      color: var(--green);
      margin: 0;
    }}
    .badge {{
      display: inline-block;
      background: var(--warn-bg);
      color: var(--green);
      border: 1px solid var(--green-soft);
      border-radius: 999px;
      padding: 2px 10px;
      font-size: 0.78rem;
      font-weight: 600;
    }}
    .lang-nav {{
      display: flex;
      gap: 8px;
      font-size: 0.9rem;
    }}
    .lang-nav a {{
      color: var(--green);
      font-weight: 600;
      text-decoration: none;
      padding: 4px 10px;
      border: 1px solid var(--border);
      border-radius: 999px;
      background: var(--bg);
    }}
    .subtitle {{
      margin: 6px 0 16px;
      color: var(--muted);
      font-size: 0.96rem;
    }}
    .download-btn {{
      display: block;
      width: 100%;
      text-align: center;
      background: var(--green);
      color: #FFFFFF;
      text-decoration: none;
      font-weight: 700;
      font-size: 1.05rem;
      padding: 14px 18px;
      border-radius: 12px;
      margin-bottom: 12px;
    }}
    .meta {{
      font-size: 0.86rem;
      color: var(--muted);
      background: var(--bg);
      border-radius: 10px;
      padding: 10px 12px;
      word-break: break-all;
    }}
    .meta code {{
      font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
      font-size: 0.82rem;
      color: var(--ink);
    }}
    .meta details {{
      margin-top: 6px;
    }}
    .meta summary {{
      cursor: pointer;
      color: var(--green);
      font-weight: 600;
    }}
    h2 {{
      margin: 0 0 12px;
      font-size: 1.2rem;
      color: var(--green);
      display: flex;
      justify-content: space-between;
      align-items: center;
      gap: 8px;
    }}
    h3 {{
      margin: 16px 0 6px;
      font-size: 1rem;
      color: var(--ink);
    }}
    p {{
      margin: 6px 0 10px;
    }}
    ol, ul {{
      margin: 6px 0 10px;
      padding-left: 20px;
    }}
    li {{
      margin-bottom: 6px;
    }}
    .notice {{
      background: var(--warn-bg);
      border-left: 4px solid var(--green);
      border-radius: 8px;
      padding: 10px 12px;
      margin-top: 12px;
      font-size: 0.92rem;
    }}
    .back-link {{
      font-size: 0.82rem;
      color: var(--muted);
      text-decoration: none;
      font-weight: 500;
    }}
  </style>
</head>
<body>
  <main>
    <section class="hero">
      <div class="top-bar">
        <h1 class="brand">Pesto <span class="badge">Demo APK</span></h1>
        <nav class="lang-nav" aria-label="Language">
          <a href="#el">Ελληνικά</a>
          <a href="#en">English</a>
        </nav>
      </div>
      <p class="subtitle">
        Φωνητική υπαγόρευση &amp; έξυπνη μορφοποίηση κειμένου για Android.
        <br>
        Voice dictation &amp; smart text formatting for Android.
      </p>
      <a class="download-btn" href="/pesto.apk">
        Λήψη Pesto APK / Download Pesto APK ({size_text})
      </a>
      <div class="meta">
        <div><strong>Μέγεθος / Size:</strong> {size_text}</div>
        <div><strong>SHA-256:</strong> <code>{short_sha}…</code></div>
        <details>
          <summary>Πλήρες SHA-256 / Full SHA-256</summary>
          <code>{clean_sha}</code>
        </details>
      </div>
    </section>

    <section id="el" class="card" lang="el">
      <h2>
        <span>Οδηγίες εγκατάστασης (Ελληνικά)</span>
        <a class="back-link" href="#en">English ↓</a>
      </h2>

      <h3>1. Απαιτήσεις συσκευής</h3>
      <ul>
        <li>
          Συσκευή με <strong>Android 13+</strong> και επεξεργαστή
          <strong>arm64</strong> (64-bit ARM).
        </li>
      </ul>

      <h3>2. Λήψη και εγκατάσταση από τον browser</h3>
      <ol>
        <li>
          Πάτησε το κουμπί λήψης παραπάνω. Αν ο Chrome εμφανίσει προειδοποίηση,
          πάτησε <strong>«Λήψη ούτως ή άλλως»</strong> (Download anyway).
        </li>
        <li>Άνοιξε το αρχείο APK που κατέβηκε.</li>
        <li>
          Ενεργοποίησε το <strong>«Εγκατάσταση άγνωστων εφαρμογών»</strong> /
          <strong>«Να επιτρέπεται από αυτή την πηγή»</strong> για τον browser
          σου και ολοκλήρωσε την εγκατάσταση.
        </li>
        <li>
          <strong>Σημείωση για Samsung (One UI 6.1.1+):</strong> Αν η
          εγκατάσταση μπλοκαριστεί, απενεργοποίησε προσωρινά τον
          <strong>Αυτόματο αποκλεισμό</strong>
          (<em>Ρυθμίσεις → Ασφάλεια και απόρρητο → Αυτόματος αποκλεισμός</em>
          / Auto Blocker).
        </li>
      </ol>

      <h3>3. Ενεργοποίηση Προσβασιμότητας («Περιορισμένη ρύθμιση»)</h3>
      <p>
        Σε Android 13–16, οι εφαρμογές εκτός Play Store απαιτούν ένα επιπλέον
        βήμα ξεκλειδώματος:
      </p>
      <ol>
        <li>
          Πρώτα προσπάθησε να ενεργοποιήσεις το Pesto στις
          <strong>Ρυθμίσεις → Προσβασιμότητα → Ληφθείσες / Εγκατεστημένες
          εφαρμογές</strong>, ώστε να εμφανιστεί το παράθυρο
          <em>«Περιορισμένη ρύθμιση»</em> (η επιλογή ξεκλειδώματος παραμένει
          κρυφή μέχρι να εμφανιστεί αυτό το μήνυμα).
        </li>
        <li>
          Έπειτα άνοιξε <strong>Ρυθμίσεις → Εφαρμογές → Pesto</strong>
          (Πληροφορίες εφαρμογής):
          <ul>
            <li>
              <strong>Stock Android / Pixel (13–16):</strong> πάτησε
              <strong>⋮</strong> (πάνω δεξιά) →
              <strong>Να επιτρέπονται οι περιορισμένες ρυθμίσεις</strong>
              (ή κύλησε στο κάτω μέρος της οθόνης σε νεότερες εκδόσεις
              Android 15/16).
            </li>
            <li>
              <strong>Samsung:</strong> πάτησε <strong>⋮</strong> (πάνω δεξιά)
              ή στο κάτω μέρος των Πληροφοριών εφαρμογής →
              <strong>Να επιτρέπονται οι περιορισμένες ρυθμίσεις</strong>.
            </li>
            <li>
              <strong>Xiaomi / Redmi / POCO (MIUI 14 / HyperOS):</strong>
              κύλησε στο <strong>κάτω μέρος των Πληροφοριών εφαρμογής</strong>
              → <strong>Να επιτρέπονται οι περιορισμένες ρυθμίσεις</strong>
              (και ενεργοποίησε <em>Αυτόματη εκκίνηση</em> &amp;
              <em>Μπαταρία: Χωρίς περιορισμούς</em>).
            </li>
          </ul>
        </li>
        <li>
          Επίστρεψε στην <strong>Προσβασιμότητα</strong> και ενεργοποίησε
          το <strong>Pesto</strong>.
        </li>
      </ol>

      <div class="notice">
        <strong>Ενημέρωση απορρήτου (Demo):</strong> Κατά τη διάρκεια του
        demo, ο ήχος της υπαγόρευσης και το κείμενο αποστέλλονται σε εξωτερικές
        υπηρεσίες cloud (<strong>Soniox</strong> για αναγνώριση ομιλίας και
        <strong>Anthropic Claude Haiku</strong> για μορφοποίηση/βοηθό).
      </div>
    </section>

    <section id="en" class="card" lang="en">
      <h2>
        <span>Install instructions (English)</span>
        <a class="back-link" href="#el">Ελληνικά ↑</a>
      </h2>

      <h3>1. Requirements</h3>
      <ul>
        <li>
          <strong>Android 13+</strong> device with an <strong>arm64</strong>
          (64-bit ARM) CPU.
        </li>
      </ul>

      <h3>2. Browser install steps</h3>
      <ol>
        <li>
          Tap the download button above. If Chrome warns about the file, tap
          <strong>Download anyway</strong>.
        </li>
        <li>Open the downloaded APK.</li>
        <li>
          Enable <strong>Install unknown apps</strong> /
          <strong>Allow from this source</strong> for your browser and install.
        </li>
        <li>
          <strong>Samsung One UI 6.1.1+ note:</strong> If installation is
          blocked, turn off <strong>Auto Blocker</strong>
          (<em>Settings → Security and privacy → Auto Blocker</em>).
        </li>
      </ol>

      <h3>3. Accessibility (“Restricted settings” unlock)</h3>
      <p>
        On Android 13–16, sideloaded apps require unlocking restricted settings:
      </p>
      <ol>
        <li>
          First try turning <strong>Pesto</strong> ON in
          <strong>Settings → Accessibility → Downloaded / Installed
          apps</strong> so Android shows the <em>“Restricted setting”</em>
          popup (the unlock option stays hidden until triggered).
        </li>
        <li>
          Next, open <strong>Settings → Apps → Pesto</strong> (App Info):
          <ul>
            <li>
              <strong>Stock Android / Pixel (13–16):</strong> tap
              <strong>⋮</strong> (top-right) →
              <strong>Allow restricted settings</strong> (or scroll to the
              bottom on some Android 15/16 builds).
            </li>
            <li>
              <strong>Samsung:</strong> tap <strong>⋮</strong> (top-right) or
              scroll to the bottom of App Info →
              <strong>Allow restricted settings</strong>.
            </li>
            <li>
              <strong>Xiaomi / Redmi / POCO (MIUI 14 / HyperOS):</strong> scroll
              to the <strong>bottom of App Info</strong> →
              <strong>Allow restricted settings</strong> (and set
              <em>Autostart</em> ON &amp; <em>Battery: No restrictions</em>).
            </li>
          </ul>
        </li>
        <li>
          Return to <strong>Accessibility</strong> and switch
          <strong>Pesto</strong> ON.
        </li>
      </ol>

      <div class="notice">
        <strong>Privacy notice (Demo):</strong> During this demo, speech audio
        is sent to external cloud services (<strong>Soniox</strong> for
        speech-to-text and <strong>Anthropic Claude Haiku</strong> for text
        formatting and the assistant).
      </div>
    </section>
  </main>
</body>
</html>
"""
