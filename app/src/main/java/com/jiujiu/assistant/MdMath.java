package com.jiujiu.assistant;

import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MdMath — render assistant text with math symbols + lightweight markdown.
 * Zero external dependencies. Pure static, safe on partial (streaming) text.
 */
public final class MdMath {
    private MdMath() {}

    // ---------- superscript / subscript maps ----------
    static final String SUP_FROM = "0123456789+-=()nitiabdheoxyzlvkmgrspc";
    static final String SUP_TO   = "\u2070\u00b9\u00b2\u00b3\u2074\u2075\u2076\u2077\u2078\u2079"
        + "\u207a\u207b\u207c\u207d\u207e"
        + "\u207f\u1d66\u1d57\u1d66\u1d43\u1d47\u1d48\u02b0\u1d49\u1d52\u02e3\u1d69\u02e5"
        + "\u02e1\u1d5b\u1d4f\u1d50\u0262\u02b3\u02e2\u1d56\u1d9c";
    static final String SUB_FROM = "0123456789+-=()aehiljkmnoprstuvx";
    static final String SUB_TO   = "\u2080\u2081\u2082\u2083\u2084\u2085\u2086\u2087\u2088\u2089"
        + "\u208a\u208b\u208c\u208d\u208e"
        + "\u2090\u2091\u2095\u1d62\u2097\u2c7c\u2096\u2098\u2099\u2092\u209a\u1d63\u209b\u209c\u1d64\u1d65\u2093";

    static String toSup(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) sb.append(mapChar(SUP_FROM, SUP_TO, c));
        return sb.toString();
    }
    static String toSub(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) sb.append(mapChar(SUB_FROM, SUB_TO, c));
        return sb.toString();
    }
    static char mapChar(String from, String to, char c) {
        // uppercase variants
        char u = Character.toUpperCase(c);
        int i = from.indexOf(c);
        if (i < 0) i = from.indexOf(u);
        if (i < 0) return c;
        return to.charAt(i);
    }

    // ---------- LaTeX command table ----------
    static final String[][] LATEX_CMDS = {
        {"times", "\u00d7"}, {"div", "\u00f7"}, {"cdot", "\u00b7"}, {"ast", "\u2217"}, {"star", "\u22c6"},
        {"pm", "\u00b1"}, {"mp", "\u2213"}, {"leq", "\u2264"}, {"le", "\u2264"}, {"geq", "\u2265"}, {"ge", "\u2265"},
        {"neq", "\u2260"}, {"ne", "\u2260"}, {"approx", "\u2248"}, {"equiv", "\u2261"}, {"sim", "\u223c"},
        {"simeq", "\u2243"}, {"cong", "\u2245"}, {"propto", "\u221d"}, {"ll", "\u226a"}, {"gg", "\u226b"},
        {"infty", "\u221e"}, {"partial", "\u2202"}, {"nabla", "\u2207"},
        {"sum", "\u2211"}, {"prod", "\u220f"}, {"int", "\u222b"}, {"oint", "\u222e"},
        {"iint", "\u222c"}, {"iiint", "\u222d"},
        {"cup", "\u222a"}, {"cap", "\u2229"}, {"emptyset", "\u2205"}, {"varnothing", "\u2205"},
        {"in", "\u2208"}, {"notin", "\u2209"}, {"ni", "\u220b"},
        {"subset", "\u2282"}, {"subseteq", "\u2286"}, {"supset", "\u2283"}, {"supseteq", "\u2287"},
        {"forall", "\u2200"}, {"exists", "\u2203"}, {"nexists", "\u2204"},
        {"angle", "\u2220"}, {"perp", "\u22a5"}, {"parallel", "\u2225"}, {"backslash", "\u2216"},
        {"therefore", "\u2234"}, {"because", "\u2235"}, {"because", "\u2235"},
        {"ldots", "\u2026"}, {"cdots", "\u22ef"}, {"vdots", "\u22ee"}, {"ddots", "\u22f1"},
        {"rightarrow", "\u2192"}, {"to", "\u2192"}, {"leftarrow", "\u2190"}, {"gets", "\u2190"},
        {"Rightarrow", "\u21d2"}, {"Leftarrow", "\u21d0"}, {"leftrightarrow", "\u2194"},
        {"Leftrightarrow", "\u21d4"}, {"uparrow", "\u2191"}, {"downarrow", "\u2193"},
        {"mapsto", "\u21a6"}, {"mid", "\u2223"}, {"nmid", "\u2224"},
        {"degree", "\u00b0"}, {"prime", "\u2032"}, {"Omega", "\u03a9"}, {"omega", "\u03c9"},
        {"alpha", "\u03b1"}, {"beta", "\u03b2"}, {"gamma", "\u03b3"}, {"Gamma", "\u0393"},
        {"delta", "\u03b4"}, {"Delta", "\u0394"}, {"epsilon", "\u03b5"}, {"varepsilon", "\u03b5"},
        {"zeta", "\u03b6"}, {"eta", "\u03b7"}, {"theta", "\u03b8"}, {"Theta", "\u0398"},
        {"vartheta", "\u03d1"}, {"iota", "\u03b9"}, {"kappa", "\u03ba"}, {"lambda", "\u03bb"},
        {"Lambda", "\u039b"}, {"mu", "\u03bc"}, {"nu", "\u03bd"}, {"xi", "\u03be"}, {"Xi", "\u039e"},
        {"rho", "\u03c1"}, {"sigma", "\u03c3"}, {"Sigma", "\u03a3"}, {"tau", "\u03c4"},
        {"upsilon", "\u03c5"}, {"Upsilon", "\u03a5"}, {"phi", "\u03c6"}, {"Phi", "\u03a6"},
        {"varphi", "\u03c6"}, {"chi", "\u03c7"}, {"psi", "\u03c8"}, {"Psi", "\u03a8"},
        {"pi", "\u03c0"}, {"Pi", "\u03a0"},
        {"lim", "lim"}, {"log", "log"}, {"ln", "ln"}, {"lg", "lg"}, {"sin", "sin"}, {"cos", "cos"},
        {"tan", "tan"}, {"cot", "cot"}, {"sec", "sec"}, {"csc", "csc"}, {"max", "max"}, {"min", "min"},
        {"deg", "deg"}, {"exp", "exp"}, {"mod", "mod"}, {"gcd", "gcd"}, {"lcm", "lcm"},
    };

    // ---------- brace group reading ----------
    // Read a {..} or bare-token group starting at index i (s[i] == '{' or a letter).
    // Returns end index (after the group). Content extracted separately.
    static int readGroup(String s, int i) {
        if (i >= s.length()) return i;
        if (s.charAt(i) == '{') {
            int depth = 0;
            for (int j = i; j < s.length(); j++) {
                char c = s.charAt(j);
                if (c == '{') depth++;
                else if (c == '}') { depth--; if (depth == 0) return j + 1; }
            }
            return s.length();
        }
        // bare token: single char or command name
        if (Character.isLetterOrDigit(s.charAt(i))) {
            int j = i;
            while (j < s.length() && Character.isLetterOrDigit(s.charAt(j))) j++;
            return j;
        }
        return i + 1;
    }
    static String groupContent(String s, int start, int end) {
        String g = s.substring(start, end);
        if (g.length() >= 2 && g.charAt(0) == '{' && g.charAt(g.length() - 1) == '}')
            return g.substring(1, g.length() - 1);
        return g;
    }

    // Convert LaTeX fragment to unicode-ish plain text.
    static String latex(String s) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        int guard = 0;
        while (i < s.length() && guard++ < 20000) {
            char c = s.charAt(i);
            if (c == '\\') {
                // \frac{A}{B}
                if (s.startsWith("\\frac", i) || s.startsWith("\\dfrac", i) || s.startsWith("\\tfrac", i)) {
                    int p = i + (s.startsWith("\\dfrac", i) ? 6 : 5);
                    int e1 = readGroup(s, p);
                    String a = groupContent(s, p, e1);
                    int e2 = readGroup(s, e1);
                    String b = groupContent(s, e1, e2);
                    a = latex(a); b = latex(b);
                    out.append(a.length() > 1 ? "(" + a + ")" : a).append("\u2044").append(b.length() > 1 ? "(" + b + ")" : b);
                    i = e2; continue;
                }
                if (s.startsWith("\\sqrt", i)) {
                    int p = i + 5;
                    int e = readGroup(s, p);
                    String a = latex(groupContent(s, p, e));
                    out.append("\u221a").append(a.length() > 1 ? "(" + a + ")" : a);
                    i = e; continue;
                }
                // named command
                int j = i + 1;
                while (j < s.length() && Character.isLetter(s.charAt(j))) j++;
                String cmd = (j > i + 1) ? s.substring(i + 1, j) : "";
                if (cmd.length() > 0) {
                    String rep = null;
                    for (String[] kv : LATEX_CMDS) if (kv[0].equals(cmd)) { rep = kv[1]; break; }
                    if (rep == null) rep = cmd; // unknown command: keep the name
                    if (cmd.equals("left") || cmd.equals("right") || cmd.equals("mathrm")
                            || cmd.equals("text") || cmd.equals("textrm") || cmd.equals("displaystyle")
                            || cmd.equals("textstyle") || cmd.equals("mathit") || cmd.equals("boldsymbol")) {
                        // skip wrapper keyword; content handled by later passes
                    } else if (cmd.equals("begin") || cmd.equals("end") || cmd.equals("item")
                            || cmd.equals("label") || cmd.equals("tag") || cmd.equals("ref")
                            || cmd.equals("eqref") || cmd.equals("cite") || cmd.equals("includegraphics")) {
                        // skip wrapper keyword AND its {..} argument
                        if (j < s.length() && s.charAt(j) == '{') {
                            int e = readGroup(s, j);
                            if (e > j) { i = e; continue; }
                        }
                    } else {
                        out.append(rep);
                    }
                    i = j; continue;
                }
                // escaped punctuation: \{ \} \% \$ \, \; \: \! \  etc.
                if (j < s.length()) {
                    char n = s.charAt(j);
                    if (n == '{' || n == '}') { out.append(n); i = j + 1; continue; }
                    if (n == '%' || n == '$' || n == '&' || n == '#' || n == '_') { out.append(n); i = j + 1; continue; }
                    if (n == ',' || n == ';' || n == ':' || n == '!' || n == ' ') { i = j + 1; continue; }
                    out.append(n); i = j + 1; continue;
                }
                i = j; continue;
            }
            if (c == '^' || c == '_') {
                boolean sup = (c == '^');
                int p = i + 1;
                if (p < s.length()) {
                    int e = readGroup(s, p);
                    String g = groupContent(s, p, e);
                    g = latex(g);
                    out.append(sup ? toSup(g) : toSub(g));
                    i = e; continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    // Strip math delimiters and convert contents. Handles $$..$$, $..$, \(..), \[..].
    static String stripMathDelims(String s) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if ((c == '$' || c == '\\') && i + 1 < s.length()) {
                String d2 = s.substring(i, i + 2);
                if (d2.equals("$$")) {
                    int e = s.indexOf("$$", i + 2);
                    if (e > i) {
                        out.append('\n').append(latex(s.substring(i + 2, e).trim())).append('\n');
                        i = e + 2; continue;
                    }
                }
                if (c == '$') {
                    int e = s.indexOf('$', i + 1);
                    if (e > i) {
                        out.append(latex(s.substring(i + 1, e).trim()));
                        i = e + 1; continue;
                    }
                }
                if (d2.equals("\\(")) {
                    int e = s.indexOf("\\)", i + 2);
                    if (e > i) {
                        out.append(latex(s.substring(i + 2, e).trim()));
                        i = e + 2; continue;
                    }
                }
                if (d2.equals("\\[")) {
                    int e = s.indexOf("\\]", i + 2);
                    if (e > i) {
                        out.append('\n').append(latex(s.substring(i + 2, e).trim())).append('\n');
                        i = e + 2; continue;
                    }
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    // ---------- placeholders for code ----------
    static final String PH = "\u0000";

    // ---------- markdown line-level ----------
    static SpannableStringBuilder renderMarkdown(String text) {
        SpannableStringBuilder ssb = new SpannableStringBuilder();
        String[] lines = text.split("\n", -1);
        for (int li = 0; li < lines.length; li++) {
            String ln = lines[li];
            String trim = ln.trim();
            // headings
            if (trim.startsWith("#")) {
                int h = 0;
                while (h < trim.length() && h < 4 && trim.charAt(h) == '#') h++;
                String body = trim.substring(h).trim();
                if (body.length() > 0) {
                    appendInline(ssb, body, false);
                    int st = ssb.length();
                    ssb.setSpan(new RelativeSizeSpan(h == 1 ? 1.25f : h == 2 ? 1.15f : 1.05f),
                            st - body.length(), ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    ssb.setSpan(new StyleSpan(android.graphics.Typeface.BOLD),
                            st - body.length(), ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            } else if (trim.equals("---") || trim.equals("***") || trim.equals("___")) {
                ssb.append("\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500\u2500");
            } else if (trim.startsWith("> ")) {
                ssb.append("\u2502 ");
                appendInline(ssb, trim.substring(2), true);
            } else {
                // list bullets
                String prefix = "";
                String rest = ln;
                Matcher mb = Pattern.compile("^(\\s*)[-*\u2022]\\s+").matcher(ln);
                Matcher mn = Pattern.compile("^(\\s*)(\\d+)[.)]\\s+").matcher(ln);
                if (mb.find()) { prefix = mb.group(1) + "\u2022 "; rest = ln.substring(mb.end()); }
                else if (mn.find()) { prefix = mn.group(1) + mn.group(2) + ". "; rest = ln.substring(mn.end()); }
                if (prefix.length() > 0) {
                    ssb.append(prefix);
                    appendInline(ssb, rest, false);
                } else {
                    appendInline(ssb, ln, false);
                }
            }
            if (li < lines.length - 1) ssb.append('\n');
        }
        return ssb;
    }

    // ---------- inline: bold / italic / code / links ----------
    static void appendInline(SpannableStringBuilder ssb, String s, boolean dim) {
        int i = 0;
        int guard = 0;
        while (i < s.length() && guard++ < 20000) {
            char c = s.charAt(i);
            // inline code
            if (c == '`') {
                int e = s.indexOf('`', i + 1);
                if (e > i) {
                    int st = ssb.length();
                    ssb.append(s, i + 1, e);
                    ssb.setSpan(new TypefaceSpan("monospace"), st, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    ssb.setSpan(new BackgroundColorSpan(0x22FFFFFF), st, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = e + 1; continue;
                }
            }
            // bold **x** or __x__
            if ((c == '*' && i + 1 < s.length() && s.charAt(i + 1) == '*')
                    || (c == '_' && i + 1 < s.length() && s.charAt(i + 1) == '_')) {
                char d = c;
                int e = s.indexOf(new String(new char[]{d, d}), i + 2);
                if (e > i + 1) {
                    int st = ssb.length();
                    appendInlineRaw(ssb, s.substring(i + 2, e), dim);
                    ssb.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), st, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = e + 2; continue;
                }
            }
            // italic *x* (single)
            if (c == '*' && i + 1 < s.length() && s.charAt(i + 1) != '*' && s.charAt(i + 1) != ' ') {
                int e = s.indexOf('*', i + 1);
                if (e > i + 1) {
                    int st = ssb.length();
                    appendInlineRaw(ssb, s.substring(i + 1, e), dim);
                    ssb.setSpan(new StyleSpan(android.graphics.Typeface.ITALIC), st, ssb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    i = e + 1; continue;
                }
            }
            // link [text](url)
            if (c == '[') {
                int e1 = s.indexOf(']', i + 1);
                if (e1 > i && e1 + 1 < s.length() && s.charAt(e1 + 1) == '(') {
                    int e2 = s.indexOf(')', e1 + 2);
                    if (e2 > e1) {
                        ssb.append(s, i + 1, e1);
                        i = e2 + 1; continue;
                    }
                }
            }
            ssb.append(c);
            i++;
        }
    }
    static void appendInlineRaw(SpannableStringBuilder ssb, String s, boolean dim) {
        // math inside inline emphasis: convert latex too
        ssb.append(stripMathDelims(s));
    }

    // ---------- main entry ----------
    /** 解析结果缓存：切换会话时同一段文本不重复跑 Markdown/LaTeX 解析。 */
    static final android.util.LruCache<String, CharSequence> CACHE =
            new android.util.LruCache<String, CharSequence>(48) {
                @Override protected int sizeOf(String k, CharSequence v) {
                    return Math.max(1, k.length() / 2048);
                }
            };

    public static CharSequence render(String raw) {
        if (raw == null || raw.isEmpty()) return raw == null ? "" : raw;
        CharSequence hit = CACHE.get(raw);
        if (hit != null) return hit;
        CharSequence res = render0(raw);
        if (raw.length() <= 60000) CACHE.put(raw, res);
        return res;
    }

    static CharSequence render0(String raw) {
        if (raw == null || raw.isEmpty()) return raw == null ? "" : raw;
        try {
            String s = raw.replace("\r\n", "\n").replace('\r', '\n');
            // 1) protect fenced code blocks
            List<String> blocks = new ArrayList<String>();
            Pattern fence = Pattern.compile("```[a-zA-Z0-9]*\\n?[\\s\\S]*?```");
            Matcher fm = fence.matcher(s);
            StringBuffer sb = new StringBuffer();
            while (fm.find()) {
                String blk = fm.group();
                String body = blk;
                int nl = blk.indexOf('\n');
                if (blk.startsWith("```") && nl > 0) body = blk.substring(nl + 1, blk.length() - 3);
                else body = blk.substring(3, blk.length() - 3);
                String ph = PH + "B" + blocks.size() + PH;
                blocks.add(body);
                fm.appendReplacement(sb, Matcher.quoteReplacement(ph));
            }
            fm.appendTail(sb);
            s = sb.toString();
            // 2) protect inline code
            List<String> inl = new ArrayList<String>();
            StringBuffer sb2 = new StringBuffer();
            Pattern inlP = Pattern.compile("`[^`\n]+`");
            Matcher im = inlP.matcher(s);
            while (im.find()) {
                String ph = PH + "I" + inl.size() + PH;
                inl.add(im.group().substring(1, im.group().length() - 1));
                im.appendReplacement(sb2, Matcher.quoteReplacement(ph));
            }
            im.appendTail(sb2);
            s = sb2.toString();
            // 3) math delimiters + latex
            s = stripMathDelims(s);
            // stray latex commands outside delimiters (models often forget $)
            if (s.indexOf('\\') >= 0) s = latex(s);
            // 4) markdown
            SpannableStringBuilder out = renderMarkdown(s);
            // 5) restore placeholders
            restoreCode(out, blocks, inl);
            return out;
        } catch (Throwable t) {
            return raw; // streaming partial text or oddity: fall back to plain
        }
    }

    static void restoreCode(SpannableStringBuilder out, List<String> blocks, List<String> inl) {
        // walk repeatedly: placeholders may be adjacent
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 100) {
            changed = false;
            CharSequence cs = out;
            for (int k = 0; k < cs.length(); k++) {
                if (cs.charAt(k) == PH.charAt(0)) {
                    // find PH token
                    int e = indexOfPH(cs, k);
                    if (e < 0) continue;
                    String token = cs.toString().substring(k + 1, e); // B0 / I3
                    String body;
                    boolean isBlock;
                    if (token.startsWith("B")) {
                        int idx = Integer.parseInt(token.substring(1));
                        if (idx >= blocks.size()) continue;
                        body = "\n" + blocks.get(idx) + "\n";
                        isBlock = true;
                    } else {
                        int idx = Integer.parseInt(token.substring(1));
                        if (idx >= inl.size()) continue;
                        body = inl.get(idx);
                        isBlock = false;
                    }
                    int st = out.length();
                    out.replace(k, e + 1, body);
                    out.setSpan(new TypefaceSpan("monospace"), st, st + body.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    if (isBlock) out.setSpan(new BackgroundColorSpan(0x1AFFFFFF), st, st + body.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    changed = true;
                    break;
                }
            }
        }
    }
    static char phChar() { return PH.charAt(0); }
    static char phCharAtGuard() { return PH.charAt(0); }
    static int indexOfPH(CharSequence cs, int from) {
        for (int j = from + 1; j < cs.length(); j++) if (cs.charAt(j) == PH.charAt(0)) return j;
        return -1;
    }
}