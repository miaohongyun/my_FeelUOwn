package org.feeluown.mobile

/**
 * 电视端歌词页面的静态资源。
 *
 * 页面只轮询歌词快照，按 `positionMs + (now - emittedAtMs)` 估算进度；没有逐字时间数据时
 * 只做整句展示，绝不插值伪造逐字进度。页面与脚本不引用任何外部地址、Cookie 或媒体链接，
 * 所有文本均通过 textContent 写入，避免把歌词内容当 HTML 解析。
 */
internal object TvLyricsWebAssets {
    /** 生成完整歌词页面；[receiverKey] 为空时由页面从 sessionStorage 读取。 */
    fun pageHtml(sessionId: String, receiverKey: String?): String = buildString {
        append("<!doctype html>\n")
        append("<html lang=\"zh-CN\">\n<head>\n")
        append("<meta charset=\"utf-8\">\n")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        append("<title>电视歌词</title>\n")
        append("<style>\n").append(style()).append("\n</style>\n")
        append("</head>\n<body>\n")
        append("<main id=\"app\">\n")
        append("  <header><h1 id=\"title\"></h1><p id=\"artists\"></p></header>\n")
        append("  <section id=\"lyrics\">\n")
        append("    <p id=\"current\"></p>\n")
        append("    <p id=\"translation\"></p>\n")
        append("    <p id=\"next\"></p>\n")
        append("  </section>\n")
        append("  <div id=\"bar\"><div id=\"progress\"></div></div>\n")
        append("  <p id=\"status\"></p>\n")
        append("</main>\n")
        append("<script>\n").append(script(sessionId, receiverKey)).append("\n</script>\n")
        append("</body>\n</html>\n")
    }

    /** 页面脚本；[sessionId] 与 [receiverKey] 为空时从当前路径与会话存储读取。 */
    fun script(sessionId: String?, receiverKey: String?): String {
        val sessionLiteral = sessionId?.let { "\"${escapeJsString(it)}\"" } ?: "\"\""
        val keyLiteral = receiverKey?.let { "\"${escapeJsString(it)}\"" } ?: "\"\""
        return """
(function () {
  var inlineSession = $sessionLiteral;
  var inlineKey = $keyLiteral;
  var pathParts = location.pathname.split("/").filter(function (part) { return part.length > 0; });
  var sessionId = inlineSession || (pathParts.length >= 2 && pathParts[0] === "lyrics" ? pathParts[1] : "");
  var storageName = "fuoTvLyricsKey:" + sessionId;
  var receiverKey = inlineKey || "";
  if (!receiverKey) {
    try { receiverKey = sessionStorage.getItem(storageName) || ""; } catch (error) { receiverKey = ""; }
  } else {
    try { sessionStorage.setItem(storageName, receiverKey); } catch (error) { /* 会话存储不可用时仅保留内存中的凭据 */ }
  }
  var snapshotPath = "/lyrics/" + sessionId + "/snapshot";
  var lastSequence = 0;
  var snapshot = null;
  var receivedAt = 0;
  var stopped = false;

  function setText(id, value) {
    var node = document.getElementById(id);
    if (node) node.textContent = value == null ? "" : String(value);
  }

  function estimatePositionMs() {
    if (!snapshot || snapshot.positionMs == null) return null;
    var now = snapshot.emittedAtMs + (performance.now() - receivedAt);
    var estimated = snapshot.positionMs + (now - snapshot.emittedAtMs);
    if (estimated < 0) estimated = 0;
    if (snapshot.durationMs != null && snapshot.durationMs > 0 && estimated > snapshot.durationMs) {
      estimated = snapshot.durationMs;
    }
    return estimated;
  }

  function renderCurrentLine(positionMs) {
    var box = document.getElementById("current");
    if (!box) return;
    var current = snapshot.currentLine;
    box.textContent = "";
    if (!current) return;
    var words = Array.isArray(snapshot.currentWords) ? snapshot.currentWords : [];
    if (snapshot.hasWordTiming && words.length > 0 && positionMs != null) {
      var activeIndex = -1;
      for (var i = 0; i < words.length; i += 1) {
        if (words[i].startMs <= positionMs) activeIndex = i;
      }
      for (var j = 0; j < words.length; j += 1) {
        var span = document.createElement("span");
        span.textContent = words[j].text;
        span.className = j <= activeIndex ? "word word-active" : "word";
        box.appendChild(span);
      }
      return;
    }
    box.textContent = current.text;
  }

  function render() {
    if (!snapshot) return;
    var positionMs = estimatePositionMs();
    var track = snapshot.track || {};
    setText("title", track.title || "");
    setText("artists", track.artists || "");
    renderCurrentLine(positionMs);
    setText("translation", snapshot.translation || "");
    setText("next", snapshot.nextLine ? snapshot.nextLine.text : "");
    var progress = document.getElementById("progress");
    if (progress && positionMs != null && snapshot.durationMs != null && snapshot.durationMs > 0) {
      var ratio = positionMs / snapshot.durationMs;
      if (ratio < 0) ratio = 0;
      if (ratio > 1) ratio = 1;
      progress.style.width = (ratio * 100).toFixed(1) + "%";
    }
  }

  function stopWith(message) {
    stopped = true;
    setText("status", message);
  }

  function poll() {
    if (stopped) return;
    if (!receiverKey) {
      stopWith("请扫描手机上的投屏歌词授权二维码");
      return;
    }
    fetch(snapshotPath, {
      method: "GET",
      cache: "no-store",
      headers: { "X-Lyrics-Key": receiverKey }
    }).then(function (response) {
      if (response.status === 401 || response.status === 403 || response.status === 404 || response.status === 410) {
        stopWith("投屏歌词已结束");
        return null;
      }
      if (!response.ok) return null;
      return response.json();
    }).then(function (next) {
      if (!next || typeof next !== "object" || !next.track) return;
      if (typeof next.sequence === "number" && next.sequence <= lastSequence) return;
      lastSequence = typeof next.sequence === "number" ? next.sequence : lastSequence + 1;
      snapshot = next;
      receivedAt = performance.now();
      setText("status", "");
      render();
    }).catch(function () {
      setText("status", "正在重连…");
    }).then(function () {
      if (!stopped) setTimeout(poll, 300);
    });
  }

  if (!receiverKey) {
    setText("status", "请扫描手机上的投屏歌词授权二维码");
  } else {
    setText("status", "正在连接…");
    poll();
  }
  setInterval(render, 100);
})();
""".trimIndent()
    }

    /** 页面样式；不引用任何外部资源。 */
    fun style(): String = """
* { box-sizing: border-box; }
body { margin: 0; background: #0f1115; color: #f5f7fa; font-family: -apple-system, "Noto Sans CJK SC", "Microsoft YaHei", sans-serif; }
#app { min-height: 100vh; display: flex; flex-direction: column; justify-content: center; gap: 24px; padding: 6vw; }
header h1 { margin: 0; font-size: 5vw; font-weight: 600; }
header p { margin: 8px 0 0; font-size: 2.4vw; color: #9aa4b2; }
#lyrics p { margin: 0 0 12px; }
#current { font-size: 4.4vw; line-height: 1.35; font-weight: 600; }
#translation { font-size: 2.6vw; color: #9aa4b2; }
#next { font-size: 2.8vw; color: #6f7a89; }
.word { opacity: 0.55; }
.word-active { opacity: 1; color: #7cd6ff; }
#bar { height: 6px; background: #232833; border-radius: 3px; overflow: hidden; }
#progress { height: 100%; width: 0; background: #7cd6ff; }
#status { font-size: 2.4vw; color: #9aa4b2; min-height: 1.2em; }
""".trimIndent()

    private fun escapeJsString(value: String): String = buildString {
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '<' -> append("\\u003c")
                '>' -> append("\\u003e")
                else -> append(ch)
            }
        }
    }
}
