// ===================== 全书分析专用脚本 =====================
// 本脚本只负责「姓名识别 / 别名合并」两个阶段，不参与朗读、发音人、音效、进度指针。
// Kotlin 侧以函数调用方式驱动；慢的 HTTP 请求由 Kotlin 并发调度。
// 可用绑定：analysisJson / taskJson / recordsJson / nameResultJson / aliasMetaJson / body / java
var MAX_CHARACTER = 800;
var AI_TIMEOUT = 25000;
var MAX_RACE_RETRY = 5;
var NL = String.fromCharCode(10);
var DEFAULT_API_CONFIG = {
    endpoint: "https://open.bigmodel.cn/api/paas/v4/chat/completions",
    model: "glm-4-flash",
    key: "此处替换成你的智谱AI密钥"
};

function _cfg() { return JSON.parse(analysisJson || "{}"); }
function _task(taskJson) { return JSON.parse(taskJson || "{}"); }
function _readText(path) {
    try { return String(java.readExternalFile(path) || ""); } catch (e) { return ""; }
}
function _log(msg) { try { java.log("[全书分析] " + msg); } catch (e) {} }

// ===================== 12-04：建卡结构对齐朗读规则 =====================
//
// 目标（用户令）：「全书分析出来角色都能无缝承接咱们的朗读规则」。
// 全书分析先跑完建一批卡，朗读时规则再接手这张表——两边字段语义必须一致，
// 否则规则会把分析产的卡当成「外来卡 / app 手动固定卡」而绕开它。
//
// 三个必改项（对照朗读规则 v1.7.79）：
//
// ① usageCount 必须 99，不能 100
//    规则 `characterRecords` 载入时有一条归一判据（见规则 line ~2548）：
//      「usageCount===100 且 age!=='主角' 且 **无** genderAgeHistory ⇒ app 手动固定卡，保持不动」
//    本脚本旧版恰好同时命中「100 + 无 genderAgeHistory」⇒ 判成固定卡 ⇒
//    规则主流程 `usageCount === 100` 早退分支命中 ⇒ 计数与性别年龄历史永不累积、
//    声龄重估（reEvaluateCharacter）永不触发 ⇒ **整个声龄账本对这批卡失效**。
//    规则的 resetUsageCount 就是 99（100/50 是 app「固定音色/收藏」哨兵，不可占用）。
//
// ② 必须带 genderAgeHistory
//    规则的声龄账本就是靠它累积「同一个人的性别年龄变化史」，并在 reEvaluateThreshold
//    次后触发重估。没有这个字段 = 规则认为这张卡没有历史可复用，只能每次重判。
//    格式与规则完全一致：`[{gender: <男/女/特殊>, age: <年龄段>}]`。
//
// ③ `tempVoice`（空串）——**12-04 更正：这条原注释的判据是错的，如实改**
//    原写「规则读 `record.tempVoice === undefined` 与读空串是两种语义」——**该说法不成立**。
//    12-04 逐处核过规则 v1.7.79 全部 23 处 `tempVoice`：全部是
//      ① AI 逐行分析产出的 `analysis.tempVoice`（进入 `updateTempVoiceState`），
//      ② 内存态 `tempVoiceStates`（按名字记的临时换声状态，重启即清）。
//    **规则从不读角色卡上的 `tempVoice` 字段**（`record.tempVoice` 零命中），
//    UTTS 侧同样零命中。所以这个字段目前是**惰性的**，写不写都不影响行为。
//    保留它只为结构完整（将来若规则要读，不必再改一遍分析侧）；不要拿它当「必须字段」论据。
//
// fixedVoice 保持 false：规则不用这个字段（它换声走换声面板/声龄账本，直接清 voice 即可
// 重新分配），但留着与 app 手动建卡的结构一致，无害。
function _newRecord(name, gender, age, aliases) {
    var g = String(gender || "男").trim();
    if (g !== "男" && g !== "女" && g !== "特殊") g = "男";
    var a = String(age || "").trim();
    if (!a) a = "青年";
    return {
        name: String(name || "").trim(),
        aliases: String(aliases || name || "").trim(),
        gender: g,
        age: a,
        voice: "",
        // ① 99 而非 100：见上方注释。100 会被规则当成 app 固定卡而绕开计数。
        usageCount: 99,
        // ② 声龄账本的累积基础（格式与规则逐字一致）
        genderAgeHistory: [{ gender: g, age: a }],
        // ③ 换声状态字段（本阶段未观测到，给空串而非缺字段）
        tempVoice: "",
        fixedVoice: false
    };
}
function padZero(num, len) {
    var s = String(num);
    while (s.length < len) s = "0" + s;
    return s;
}
function _isArray(a) { return Object.prototype.toString.call(a) === "[object Array]"; }
function _isDigits(s) {
    s = String(s || "");
    if (s.length < 1 || s.length > 4) return false;
    for (var i = 0; i < s.length; i++) {
        var c = s.charAt(i);
        if (c < "0" || c > "9") return false;
    }
    return true;
}
function _trimTrailingSlash(s) {
    s = String(s || "");
    while (s.length > 0 && s.charAt(s.length - 1) === "/") s = s.substring(0, s.length - 1);
    return s;
}
function _stripSeqPrefix(s) {
    s = String(s || "");
    if (s.charAt(0) === "【") {
        var end = s.indexOf("】");
        if (end > 0) s = s.substring(end + 1);
    }
    return s;
}
function _stripFence(c) {
    c = String(c == null ? "" : c).trim();
    if (c.indexOf("```") === 0) {
        c = c.substring(3).trim();
        if (c.toLowerCase().indexOf("json") === 0) c = c.substring(4).trim();
        var end = c.lastIndexOf("```");
        if (end >= 0) c = c.substring(0, end).trim();
    }
    return c;
}
function _parseApiConfigs(content) {
    content = String(content || "").trim();
    if (content === "") return [];
    if (content.indexOf("@@") === -1) {
        return [{ endpoint: DEFAULT_API_CONFIG.endpoint, model: DEFAULT_API_CONFIG.model, key: content }];
    }
    var arr = content.split("@@"), out = [];
    for (var i = 0; i + 2 < arr.length; i += 3) {
        var endpoint = String(arr[i] || "").trim();
        var model = String(arr[i + 1] || "").trim();
        var key = String(arr[i + 2] || "").trim();
        if (!key) continue;
        endpoint = _trimTrailingSlash(endpoint);
        if (endpoint && endpoint.indexOf("/chat/completions") === -1) endpoint += "/chat/completions";
        out.push({
            endpoint: endpoint || DEFAULT_API_CONFIG.endpoint,
            model: model || DEFAULT_API_CONFIG.model,
            key: key
        });
    }
    return out;
}
function _apiConfigs(scene, keyIndex) {
    var raw = _readText(_cfg().keyPath).trim();
    var namePart = raw, aliasPart = raw;
    if (raw.indexOf("##") !== -1) {
        var parts = raw.split("##");
        namePart = parts[0] || "";
        aliasPart = parts[1] || namePart;
    }
    var list = _parseApiConfigs(scene === "alias" ? aliasPart : namePart);
    if (list.length === 0) list = [DEFAULT_API_CONFIG];
    return list;
}
function _requestList(systemPrompt, userContent, scene, keyIndex, expectedKeys) {
    var cfgs = _apiConfigs(scene, keyIndex || 0);
    var out = [];
    for (var i = 0; i < MAX_RACE_RETRY; i++) {
        var cfg = cfgs[((keyIndex || 0) + i) % cfgs.length];
        var body = JSON.stringify({
            model: cfg.model,
            messages: [
                { role: "system", content: systemPrompt },
                { role: "user", content: userContent }
            ],
            temperature: 0.1,
            thinking_mode: false,
            thinking: { type: "disabled" },
            disable_think: true,
            no_chain_of_thought: true,
            do_sample: false
        });
        out.push(JSON.stringify({
            url: cfg.endpoint,
            method: "POST",
            body: body,
            headers: { "Content-Type": "application/json", "Authorization": "Bearer " + cfg.key },
            timeout: AI_TIMEOUT,
            validScene: scene === "alias" ? "alias" : "name",
            validExpected: _isArray(expectedKeys) ? expectedKeys : []
        }));
    }
    return out;
}
function _extractJsonTolerant(content) {
    var c = _stripFence(content);
    if (c === "") throw new Error("返回内容为空");
    var candidates = ["{" + c + "}", "{" + c, c + "}", c];
    var fs = c.indexOf("{"), ls = c.lastIndexOf("}");
    if (fs !== -1 && ls !== -1 && ls >= fs) candidates.push(c.substring(fs, ls + 1));
    for (var i = 0; i < candidates.length; i++) {
        try { return JSON.parse(candidates[i]); } catch (e) {}
    }
    throw new Error("返回内容无法解析为JSON");
}
function _parseBody(body) {
    var res = JSON.parse(String(body || ""));
    if (!res.choices || !res.choices[0] || !res.choices[0].message || !res.choices[0].message.content) {
        throw new Error("API返回格式错误");
    }
    return String(res.choices[0].message.content).trim();
}
function _readRecords(recordsJson) {
    try {
        var a = JSON.parse(recordsJson || "[]");
        return _isArray(a) ? a : [];
    } catch (e) { return []; }
}
function _items(nameResultJson) {
    try {
        var o = JSON.parse(nameResultJson || "{}");
        return o.items || {};
    } catch (e) { return {}; }
}
function _isChapterTitleLine(line) {
    var s = String(line || "");
    return /^第\s*[0-9一二三四五六七八九十百千零〇两]+\s*章/.test(s);
}
/**
 * 引号内只有符号（没有汉字/字母/数字），如“……”“？”“？？？”。
 * 与朗读规则 v1.7.81 的判据逐字一致：`/[^a-zA-Z0-9\u4e00-\u9fa5]/` 全中即纯符号。
 * 用途：这类句子**不送 AI 分析**（判也白判，TTS 还不会朗读它），
 * 但**正文一个字都不动**——只是不编号、不进 pairs（用户 12-09 令）。
 * 空引号“”按非纯符号处理，与朗读规则的 `+`（至少一个字符）口径保持一致。
 */
function _isPureSymbolText(t) {
    var s = String(t || "");
    if (s === "") return false;
    return !/[a-zA-Z0-9\u4e00-\u9fa5]/.test(s);
}
/**
 * 与内置朗读脚本 Z3.3 的 scanBelowDialogs 同口径，额外保留左引号在下文里的偏移，
 * 供 Kotlin 把结果写回对应章节缓存。
 */
function _scanBelowDialogs(belowText) {
    var lines = String(belowText || "").split(/\r?\n/);
    var out = [], lineStart = 0;
    for (var li = 0; li < lines.length; li++) {
        var line = lines[li];
        if (!_isChapterTitleLine(line)) {
            var idx = 0;
            while (idx < line.length) {
                var left = line.indexOf("“", idx);
                if (left < 0) break;
                var right = line.indexOf("”", left + 1);
                var rawText = right >= 0
                    ? line.substring(left + 1, right)
                    : line.substring(left + 1, Math.min(line.length, left + 1000));
                var text = String(rawText || "").replace(/^【[0-9]+】/, "");
                if (text && text.trim() !== "") out.push({ text: text, sourceOffset: lineStart + left });
                idx = right >= 0 ? right + 1 : line.length;
            }
        }
        lineStart += line.length + 1;
    }
    return out;
}

/**
 * 与内置朗读脚本 Z3.4 的 generateBatchSeqContent 完全同口径：
 * 当前段原文（保留引号外旁白，不再用 dialogs 重建）+ 下文 1000 字「原文」（保留叙述、动作、"XX说道"等提示词），
 * 补右引号后只给前 80% 的左引号编号，尾部留作只供参考的上下文。
 * 返回的 pairs 仍带 isCurrent / sourceOffset，供 Kotlin 定位章节缓存。
 */
function _buildSeqContent(t) {
    var currentDialogs = _isArray(t.dialogs) ? t.dialogs : [];
    var below = String(t.below || "");

    // 与 Z3.4 同口径：先修补畸形引号“X“Y → “X”“Y”
    var paragraph = String(t.paragraph || "").replace(/(“[^“”\n]*)(“)/g, "$1”$2");
    // 保留当前段原文（含引号外旁白），只在左引号前插序号；旧版用 dialogs 重建丢掉了旁白
    var cleanedCurrent = paragraph.replace(/【\d{1,4}】/g, "");
    var cleanedBelow = below.replace(/【\d+】/g, "");
    // 直接拼接：below 开头本身已带段落换行，不再手动加一个（多出的空行会让 AI
    // 误把“某某某说道”这类属于当前段对话的旁白归给下一段）
    var fullRawText = cleanedCurrent + cleanedBelow;
    // 当前段实际对话数按原文左引号计，可能与 dialogs.length 不一致，pairs 划分改用它
    var currentDialogCount = (cleanedCurrent.match(/“/g) || []).length;
    fullRawText = fullRawText.replace(/(“[^“”\n]*)(\n[^“”]+)($|“)/g, "$1”$2$3");
    fullRawText = fullRawText.replace(/(“[^“”\n]*)($|“)/g, "$1”$2");
    fullRawText = fullRawText.replace(/【\d{1,4}】/g, "");
    fullRawText = fullRawText.replace(/[『「【〈〉〔'']/g, "");

    var allLeftQuotes = fullRawText.match(/“/g);
    var totalQuoteCount = allLeftQuotes ? allLeftQuotes.length : 0;
    var stopAddIndex = totalQuoteCount <= 5
        ? totalQuoteCount
        : Math.max(Math.floor(totalQuoteCount * 0.8), 1);
    // 80% 截断只给下文尾部留缓冲，当前段对话必须全部编号
    if (stopAddIndex < currentDialogCount) stopAddIndex = currentDialogCount;

    // 下文标题行在原文里的左引号偏移，保存时用于定位要写 0 的章节。
    var titleLineOffsets = [];
    var belowLineStart = 0;
    var belowLines = below.split(/\r?\n/);
    for (var bi = 0; bi < belowLines.length; bi++) {
        var belowLine = belowLines[bi];
        if (_isChapterTitleLine(belowLine)) {
            var titleLeft = belowLine.indexOf("“");
            if (titleLeft >= 0) titleLineOffsets.push(belowLineStart + titleLeft);
        }
        belowLineStart += belowLine.length + 1;
    }

    var belowDialogs = _scanBelowDialogs(below);
    var belowDialogIndex = 0;
    var seqCounter = 0;
    var outLines = [];
    var pairs = [];
    var currentLineCount = cleanedCurrent.split(/\r?\n/).length;
    var textLines = fullRawText.split(/\r?\n/);
    for (var li = 0; li < textLines.length; li++) {
        var line = textLines[li];
        var isTitle = _isChapterTitleLine(line);
        var isCurrent = li < currentLineCount;
        outLines.push(line.replace(/“/g, function (match, offset) {
            seqCounter++;
            var seq = padZero(seqCounter, 2);
            // 标题引号照常编号给 AI 看；保存时由 isChapterTitle 写成 JSON 序号 0。
            if (seqCounter > stopAddIndex && !isTitle) return match;

            var right = line.indexOf("”", offset + 1);
            var rawText = right >= 0
                ? line.substring(offset + 1, right)
                : line.substring(offset + 1, Math.min(line.length, offset + 1000));
            var text = String(rawText || "").replace(/^【[0-9]+】/, "");
            var sourceOffset = 0;
            if (isTitle) {
                sourceOffset = titleLineOffsets.length ? titleLineOffsets.shift() : 0;
            } else if (!isCurrent) {
                var bd = belowDialogs[belowDialogIndex++];
                sourceOffset = bd ? bd.sourceOffset : 0;
            }
            // 纯符号引号（“……”“？”）：**不送 AI、不进 pairs**，正文原样返回（不插序号）。
            //   seqCounter 已经递增过 ⇒ 后面句子的序号仍等于「全文第几个左引号」，
            //   与缓存口径、与朗读规则侧的序号完全一致，不会错位。
            //   注意：只影响「分析」，正文与 data.json 一个字都不动（用户 12-09 令）。
            if (!isTitle && _isPureSymbolText(text)) return match;
            pairs.push({
                localSeq: seq,
                text: text,
                isCurrent: isCurrent,
                isChapterTitle: isTitle,
                sourceOffset: sourceOffset
            });
            return "【" + seq + "】" + match;
        }));
    }

    if (pairs.length === 0) {
        for (var f = 0; f < currentDialogs.length; f++) {
            // 同上：兜底路径也不把纯符号引号送分析（否则整段只有“……”时又白分析一次）
            if (_isPureSymbolText(String(currentDialogs[f].text || "").replace(/^【\d+】/, ""))) continue;
            pairs.push({
                localSeq: padZero(f + 1, 2),
                text: String(currentDialogs[f].text || "").replace(/^【\d+】/, ""),
                isCurrent: true,
                isChapterTitle: false,
                sourceOffset: 0
            });
        }
    }
    return { text: outLines.join("\n"), pairs: pairs };
}

function prepareNameRequest(taskJson) {
    var t = _task(taskJson);
    var seq = _buildSeqContent(t);
    // 整段都是纯符号（“……”）时 pairs 为空：**一个请求都不发**，省掉一次没有任何【NN】的白请求。
    // Kotlin 侧 race([]) 返回 null → nameResultJson "{}" → 后续照常走，不会误判失败。
    if (seq.pairs.length === 0) return JSON.stringify({ requests: [], pairs: [] });
    var userContent = "";
    var above = String(t.above || "");
    if (above.trim() !== "") userContent += "【上文历史内容】" + NL + above + NL;
    userContent += "【当前待分析对话内容】" + NL + seq.text;
    var expectedKeys = [];
    for (var ei = 0; ei < seq.pairs.length; ei++) expectedKeys.push(seq.pairs[ei].localSeq);
    var requests = _requestList(buildAnalyzePrompt(), userContent, "name", t.keyIndex || 0, expectedKeys);
    return JSON.stringify({ requests: requests, pairs: seq.pairs });
}

function parseNameResponse(taskJson, body) {
    try {
        var parsed = _extractJsonTolerant(_parseBody(body));
        var items = {};
        for (var key in parsed) {
            if (!parsed.hasOwnProperty(key) || !_isDigits(key)) continue;
            var it = parsed[key];
            if (!it || typeof it.name !== "string" || typeof it.gender !== "string" || typeof it.age !== "string") continue;
            var name = it.name.trim();
            if (name === "") continue;
            // 12-04：tempVoice 透传（附身/假扮/变身等临时换声状态）。
            // 与朗读规则同名字段；判不出时 AI 会输出空串，这里原样带过去。
            var outItem = {
                name: name,
                gender: it.gender.trim(),
                age: it.age.trim(),
                tempVoice: (it.tempVoice === undefined || it.tempVoice === null) ? "" : String(it.tempVoice).trim()
            };
            if (typeof it.alias === "string" && it.alias.trim() !== "") outItem.alias = it.alias.trim();
            items[padZero(parseInt(key, 10), 2)] = outItem;
        }
        return JSON.stringify({ items: items });
    } catch (e) {
        _log("姓名结果解析失败: " + e);
        return JSON.stringify({ items: {} });
    }
}
function _roleIndex(records) {
    var main = {}, alias = {};
    for (var i = 0; i < records.length; i++) {
        var r = records[i];
        if (!r || !r.name) continue;
        var n = String(r.name).trim();
        main[n] = r;
        var aliases = String(r.aliases || "").split("|");
        for (var j = 0; j < aliases.length; j++) {
            var a = String(aliases[j] || "").trim();
            if (a && a !== n) alias[a] = n;
        }
    }
    return { main: main, alias: alias };
}
var Q = String.fromCharCode(34);

function _batchNames(items) {
    var keys = [];
    for (var key in items) {
        if (items.hasOwnProperty(key)) keys.push(key);
    }
    keys.sort(function (a, b) { return parseInt(a, 10) - parseInt(b, 10); });
    var out = [], seen = {};
    for (var i = 0; i < keys.length; i++) {
        var it = items[keys[i]];
        if (!it) continue;
        var name = String(it.name || "").trim();
        if (!name || name === "未知" || seen[name]) continue;
        seen[name] = true;
        out.push({
            name: name,
            gender: String(it.gender || "男").trim() || "男",
            age: String(it.age || "青年").trim() || "青年"
        });
    }
    return out;
}
function _unknownFromBatch(records, batchNames) {
    var idx = _roleIndex(records), out = [];
    for (var i = 0; i < batchNames.length; i++) {
        var b = batchNames[i];
        if (idx.main[b.name] || idx.alias[b.name]) continue;
        out.push({ name: b.name, gender: b.gender, age: b.age });
    }
    return out;
}
function _existingRolesList(records, limit) {
    var names = [], seen = {}, aliasToMainMap = {}, usedRecords = 0;
    for (var i = 0; i < records.length; i++) {
        var r = records[i];
        if (!r || !r.name) continue;
        var mainName = String(r.name).trim();
        if (!mainName) continue;
        // 别名→主名映射覆盖全量记录：模糊补充可能把第100条之后的名字发给 AI，
        // AI 返回后要能找回主名；names 仍只取前 limit 条记录。
        var aliases = String(r.aliases || "").split("|");
        for (var j = 0; j < aliases.length; j++) {
            var alias = String(aliases[j] || "").trim();
            if (alias && alias !== mainName) aliasToMainMap[alias] = mainName;
        }
        if (usedRecords >= limit) continue;
        usedRecords++;
        if (!seen[mainName]) { seen[mainName] = true; names.push(mainName); }
        for (var k = 0; k < aliases.length; k++) {
            var alias2 = String(aliases[k] || "").trim();
            if (alias2 && alias2 !== mainName && !seen[alias2]) { seen[alias2] = true; names.push(alias2); }
        }
    }
    return { names: names, aliasToMainMap: aliasToMainMap };
}

// 模糊补充候选：从待确认名字（2~5字）按位置取所有有序两字组合，到 records[startIndex..] 的
// 主名+别名里找同时含这两个字的名字。保序优先、逆序延后，全局「所有保序在前、所有逆序在后」，
// 各自按记录顺序，合计最多 limit 个。命中别名的就放别名本身。
function buildFuzzySupplement(records, pendingNames, startIndex, limit) {
    var forward = [], reverse = [], nameSeen = {};
    for (var ri = startIndex; ri < records.length; ri++) {
        var rec = records[ri];
        if (!rec || !rec.name) continue;
        var mainName = String(rec.name).trim();
        var pool = [mainName];
        if (rec.aliases && String(rec.aliases).trim()) {
            var aa = String(rec.aliases).split("|");
            for (var ax = 0; ax < aa.length; ax++) {
                var av = String(aa[ax] || "").trim();
                if (av && av !== mainName) pool.push(av);
            }
        }
        for (var pi = 0; pi < pool.length; pi++) {
            var cand = pool[pi];
            if (!cand || nameSeen[cand]) continue;
            var hitForward = false, hitReverse = false;
            for (var ni = 0; ni < pendingNames.length; ni++) {
                var pn = String(pendingNames[ni] || "").trim();
                if (pn.length < 2 || pn.length > 5) continue;
                for (var ci = 0; ci < pn.length - 1; ci++) {
                    for (var cj = ci + 1; cj < pn.length; cj++) {
                        var c1 = pn.charAt(ci), c2 = pn.charAt(cj);
                        var p1 = cand.indexOf(c1), p2 = cand.indexOf(c2);
                        if (p1 < 0 || p2 < 0) continue;
                        if (c1 === c2 || p1 < p2) hitForward = true;
                        else if (p1 > p2) hitReverse = true;
                    }
                }
            }
            if (!hitForward && !hitReverse) continue;
            (hitForward ? forward : reverse).push(cand);
            nameSeen[cand] = true;
        }
    }
    var out = [];
    for (var f = 0; f < forward.length && out.length < limit; f++) out.push(forward[f]);
    for (var r = 0; r < reverse.length && out.length < limit; r++) out.push(reverse[r]);
    return out;
}

function _reorderByBatch(records, batchNames) {
    var idx = _roleIndex(records);
    var top = [], topSeen = {};
    for (var i = 0; i < batchNames.length; i++) {
        var bn = String(batchNames[i] && batchNames[i].name ? batchNames[i].name : "").trim();
        if (!bn) continue;
        var mainName = idx.main[bn] ? bn : (idx.alias[bn] || "");
        var rec = mainName ? idx.main[mainName] : null;
        if (rec && !topSeen[mainName]) {
            top.push(rec);
            topSeen[mainName] = true;
        }
    }
    var rest = [];
    for (var j = 0; j < records.length; j++) {
        var r = records[j];
        var n = r && r.name ? String(r.name).trim() : "";
        if (!n || !topSeen[n]) rest.push(r);
    }
    return top.concat(rest);
}
function prepareAliasRequest(taskJson, recordsJson, nameResultJson) {
    var t = _task(taskJson);
    var records = _readRecords(recordsJson);
    var items = _items(nameResultJson);
    var batchNames = _batchNames(items);
    // 姓名 AI 把同一次出场的主名+别名错当成「真名+旧称呼」返回时，
    // 两个名字都不在名单里 → 一起交给别名 API，各占一个编号；
    // 只要有一个已在名单里 → 维持保护，不交给别名 API。
    var idx0 = _roleIndex(records);
    var pairs = [], excludedNames = {};
    for (var ak in items) {
        if (!items.hasOwnProperty(ak)) continue;
        var ai = items[ak];
        if (!ai || !ai.name || !ai.alias) continue;
        var px = String(ai.name).trim(), py = String(ai.alias).trim();
        if (!px || !py || px === py) continue;
        var pxKnown = !!(idx0.main[px] || idx0.alias[px]);
        var pyKnown = !!(idx0.main[py] || idx0.alias[py]);
        if (!pxKnown && !pyKnown) {
            pairs.push({
                main: px, alias: py,
                gender: String(ai.gender || "男").trim() || "男",
                age: String(ai.age || "青年").trim() || "青年"
            });
        } else {
            excludedNames[px] = true;
        }
    }
    var unknown = [];
    var rawUnknown = _unknownFromBatch(records, batchNames);
    for (var ui = 0; ui < rawUnknown.length; ui++) {
        if (!excludedNames[String(rawUnknown[ui].name).trim()]) unknown.push(rawUnknown[ui]);
    }
    var seenUnknown = {};
    for (var si = 0; si < unknown.length; si++) seenUnknown[String(unknown[si].name).trim()] = true;
    for (var pi = 0; pi < pairs.length; pi++) {
        var pr = pairs[pi];
        var two = [
            { name: pr.main, gender: pr.gender, age: pr.age },
            { name: pr.alias, gender: pr.gender, age: pr.age }
        ];
        for (var ti = 0; ti < two.length; ti++) {
            if (!seenUnknown[two[ti].name]) {
                seenUnknown[two[ti].name] = true;
                unknown.push(two[ti]);
            }
        }
    }
    var candidates = _existingRolesList(records, 100);
    var existingNames = candidates.names;
    var requests = [];
    if (unknown.length > 0) {
        // 前100条之外，按两字相似度补充候选（保序优先、逆序延后，最多50个），只发补充进来的名字
        if (records.length > 100) {
            var pendingNames = [];
            for (var ui = 0; ui < unknown.length; ui++) pendingNames.push(String(unknown[ui].name || "").trim());
            var fuzzy = buildFuzzySupplement(records, pendingNames, 100, 50);
            var nameSeenF = {};
            for (var ei = 0; ei < existingNames.length; ei++) nameSeenF[existingNames[ei]] = true;
            for (var fi = 0; fi < fuzzy.length; fi++) {
                if (!nameSeenF[fuzzy[fi]]) { nameSeenF[fuzzy[fi]] = true; existingNames.push(fuzzy[fi]); }
            }
        }
        var nameSeqText = "";
        for (var i = 0; i < unknown.length; i++) nameSeqText += "【" + padZero(i + 1, 2) + "】" + unknown[i].name + NL;
        var ctxText = (
            String(t.prevParagraph || "") + NL +
            String(t.above || "") + NL +
            String(t.paragraph || "") + NL +
            String(t.below || "")
        ).slice(0, 3000);
        var prompt = "你是专业的小说人物同名判定AI。请判断【待确认名字列表】中每个名字，是否与【已有名字列表】中的某个名字指向同一人物（同一人的不同称呼，如字号、绰号、昵称、不同译名等）。注意：两个名字地位平等——可能是列表中的名字为主名、待确认名字为别名，也可能是待确认名字为主名、列表中的名字为别名，两种情况都算匹配。" + NL + NL +
            "【核心原则】" + NL +
            "1. 只判断两个名字是否指向同一人物，不区分谁是主名、谁是别名" + NL +
            "2. 不要仅凭字面相似度推断，需结合上下文合理关联" + NL +
            "3. 不确定的默认判定为不匹配" + NL +
            "4. 全新角色（从未出现过）判定为不匹配" + NL +
            "5. 若列表中有多个名字都可匹配，只选最可能（概率最大）的那一个即可" + NL + NL +
            (ctxText ? "【小说上下文片段】（每句前的 [某某] 是之前自动识别的说话人，仅供参考、可能有误）" + NL + ctxText + NL + NL : "") +
            "【已有名字列表】" + NL + existingNames.join(NL) + NL + NL +
            "【待确认名字列表】" + NL + nameSeqText + NL + NL +
            "【输出要求】" + NL +
            "输出严格JSON格式，键为序号（如" + Q + "01" + Q + "），值为 {isAlias: true/false, mainName: " + Q + "从【已有名字列表】中选出的、与待确认名字指向同一人物的那个名字；不匹配则为null" + Q + "}。" + NL +
            "必须覆盖所有序号。";
        var aliasExpectedKeys = [];
        for (var aki = 0; aki < unknown.length; aki++) aliasExpectedKeys.push(padZero(aki + 1, 2));
        requests = _requestList("严格遵守格式要求，仅输出JSON", prompt, "alias", t.keyIndex || 0, aliasExpectedKeys);
    }
    return JSON.stringify({
        requests: requests,
        unknownNames: unknown,
        batchNames: batchNames,
        aliasToMainMap: candidates.aliasToMainMap,
        candidateCount: existingNames.length,
        pairs: pairs
    });
}

function _parseAliasResult(body) {
    var parsed = _extractJsonTolerant(_parseBody(body));
    var out = {};
    for (var key in parsed) {
        if (!parsed.hasOwnProperty(key) || !_isDigits(key)) continue;
        var it = parsed[key];
        if (!it || typeof it.isAlias !== "boolean") continue;
        out[padZero(parseInt(key, 10), 2)] = { isAlias: it.isAlias, mainName: String(it.mainName || "").trim() };
    }
    return out;
}
// 姓名结果带 alias 时，把旧的那个称呼并到真名下；voice 等字段一律保留。
function _namesOfRecord(rec) {
    var out = [];
    var arr = String(rec.aliases || "").split("|");
    for (var i = 0; i < arr.length; i++) {
        var s = String(arr[i] || "").trim();
        if (s && out.indexOf(s) === -1) out.push(s);
    }
    return out;
}

function _findMainRecord(records, name) {
    var n = String(name || "").trim();
    if (!n) return null;
    for (var i = 0; i < records.length; i++) {
        var r = records[i];
        if (r && String(r.name || "").trim() === n) return r;
    }
    for (var j = 0; j < records.length; j++) {
        var rec = records[j];
        if (rec && _namesOfRecord(rec).indexOf(n) >= 0) return rec;
    }
    return null;
}

// alias 必须是当前名单里独立的主名记录；降为别人的别名就永久失去合并资格。
// strict=true（真名已在原名单）时，还要求这条记录的别名栏只有它自己。
function _findMergeableRecord(records, aliasName, strict) {
    var alias = String(aliasName || "").trim();
    if (!alias) return null;
    var pure = null, count = 0;
    for (var i = 0; i < records.length; i++) {
        var r = records[i];
        if (!r) continue;
        var names = _namesOfRecord(r);
        var main = String(r.name || "").trim();
        if (main === alias) {
            pure = r;
            count++;
            if (strict) {
                for (var k = 0; k < names.length; k++) if (names[k] !== alias) return null;
            }
        } else if (names.indexOf(alias) >= 0) {
            return null;
        }
    }
    return count === 1 ? pure : null;
}

// mainInfo = 本批姓名 AI 返回的 {name, gender, age}：
// 性别年龄一律以最终主名这次返回的值为准，voice 保持已分配的不动。
/**
 * 12-04：是否「用户手工设的主角卡」——与朗读规则 rectIsProtagonistRecord 同判据。
 *
 * 主角在角色管理里写入的是 age="主角"（CharacterManagerDialog.setMainCharacter）。
 * 真名扶正时必须**保留它原本的性别年龄**，不被本批 AI 识别的主名值覆盖：
 * 用户是手动指定的主角，AI 一次判断不该把它改掉。
 * （朗读规则第 4092 行就是这条保护；本脚本原先缺这层，会把主角卡的
 *   性别/年龄覆盖成 AI 这次判的值。）
 *
 * 注：本脚本不分配发音人（voice 恒为空串），所以规则里配套的
 * 「性别变了就清空 voice」这一条对本脚本无意义，不需要一并移植。
 */
function _isProtagonistRecord(rec) {
    if (!rec) return false;
    return String(rec.age || "").trim().indexOf("主角") >= 0;
}

function _mergeIntoMainRecord(records, aliasName, mainInfo) {
    var alias = String(aliasName || "").trim();
    var info = mainInfo || {};
    var main = String(info.name || "").trim();
    var mainGender = String(info.gender || "").trim();
    var mainAge = String(info.age || "").trim();
    if (!alias || !main || alias === main) return records;

    // 真名已在原名单 → 严谨；真名是全新的 → 宽松，允许旧称呼带着它的别名一起改名
    var mainRec = _findMainRecord(records, main);
    var strict = !!mainRec;
    var pure = _findMergeableRecord(records, alias, strict);
    if (!pure) return records;
    if (mainRec) {
        var finalMain = String(mainRec.name || "").trim() || main;
        var merged = _namesOfRecord(mainRec);
        if (merged.indexOf(finalMain) === -1) merged.unshift(finalMain);
        var extra = _namesOfRecord(pure);
        extra.unshift(alias);
        for (var i = 0; i < extra.length; i++) {
            if (extra[i] && merged.indexOf(extra[i]) === -1) merged.push(extra[i]);
        }
        mainRec.aliases = merged.join("|");
        // 12-04：主角卡保护——用户手工设的主角（age="主角"）保留原性别年龄，
        // 不被本批 AI 识别值覆盖（同朗读规则 line ~4092 的判定）。
        //
        // 12-04 复核补：**必须同时检查 pure（被并掉的那张别名卡）**。
        // 用户设主角时点的是角色列表里的**某一行**，而那一行可能正好是别名卡：
        // 下面那个 for 循环会把 `r === pure` 整条丢弃，若 pure 是主角卡，
        // 它的 age="主角" 就随着这张卡一起消失，mainRec 的性别年龄又照旧被 AI 覆盖
        // ⇒ 主角保护一枪没放。真机表现：用户设的主角跑完一次全书分析后标识没了，
        // 下一轮规则当普通卡处理，声龄重判、发音人被换；用户只会说「我设的主角怎么又变了」。
        var mainIsProtagonist = _isProtagonistRecord(mainRec);
        var pureIsProtagonist = _isProtagonistRecord(pure);
        if (mainIsProtagonist || pureIsProtagonist) {
            // pure 是主角卡时，把主角标识转移到幸存下来的 mainRec 上，
            // 否则并卡之后主角身份凭空蒸发（usageCount 也跟随主角口径=100）。
            if (pureIsProtagonist && !mainIsProtagonist) {
                mainRec.age = "主角";
                mainRec.usageCount = 100;
            }
            _log("【真名扶正】" + alias + " → " + main + "："
                + (mainIsProtagonist ? "原记录" : "别名卡") + "已设为主角，保留原性别年龄");
        } else {
            if (mainGender) mainRec.gender = mainGender;
            if (mainAge) mainRec.age = mainAge;
        }
        var out = [];
        for (var j = 0; j < records.length; j++) {
            var r = records[j];
            if (!r || r === pure) continue;
            if (r !== mainRec && String(r.name || "").trim() === finalMain) continue;
            out.push(r);
        }
        return out;
    }
    var oldName = String(pure.name || "").trim() || alias;
    var names = _namesOfRecord(pure);
    if (names.indexOf(oldName) === -1) names.unshift(oldName);
    if (names.indexOf(main) === -1) names.push(main);
    pure.aliases = names.join("|");
    pure.name = main;
    // 12-04：主角卡保护（同第一路）。注意这里仍要改名（name=main），
    // 但性别年龄保留——用户手工设的主角身份优先于 AI 本次判断。
    if (_isProtagonistRecord(pure)) {
        _log("【真名扶正】" + alias + " → " + main + "：原记录已设为主角，保留原性别年龄");
    } else {
        if (mainGender) pure.gender = mainGender;
        if (mainAge) pure.age = mainAge;
    }
    return records.slice();
}

function _applyAliasFromNameResult(records, nameResultJson) {
    var items = _items(nameResultJson);
    var corrections = {}, skipped = {};
    for (var key in items) {
        if (!items.hasOwnProperty(key)) continue;
        var it = items[key];
        if (!it || !it.alias || !it.name) continue;
        var a = String(it.alias).trim(), n = String(it.name).trim();
        if (!a || !n || a === n || skipped[a]) continue;
        if (corrections[a] && corrections[a].name !== n) { delete corrections[a]; skipped[a] = true; continue; }
        corrections[a] = {
            name: n,
            gender: String(it.gender || "").trim(),
            age: String(it.age || "").trim()
        };
    }
    for (var a in corrections) {
        if (!corrections.hasOwnProperty(a)) continue;
        records = _mergeIntoMainRecord(records, a, corrections[a]);
    }
    return records;
}

function parseAliasResponse(taskJson, body, recordsJson, nameResultJson, aliasMetaJson) {
    try {
        var records = _applyAliasFromNameResult(_readRecords(recordsJson), nameResultJson);
        var meta = JSON.parse(aliasMetaJson || "{}");
        var unknown = _isArray(meta.unknownNames) ? meta.unknownNames : [];
        var batchNames = _isArray(meta.batchNames) ? meta.batchNames : [];
        var aliasToMainMap = meta.aliasToMainMap || {};
        var result = {};
        if (body && String(body).trim() !== "") result = _parseAliasResult(body);
        var idx = _roleIndex(records);
        // 双新组按组统一处理：任意一个判成别名 → 两个名字一起挂到那个主角色后面；
        // 分别判给不同主名 → 以「主名」那条为准；都没判成别名 → 一起新建一条记录。
        var pairs = _isArray(meta.pairs) ? meta.pairs : [];
        var handled = {};
        for (var pi = 0; pi < pairs.length; pi++) {
            var pr = pairs[pi];
            var sx = -1, sy = -1;
            for (var uu = 0; uu < unknown.length; uu++) {
                var un = String(unknown[uu].name || "").trim();
                if (un === String(pr.main || "").trim()) sx = uu;
                if (un === String(pr.alias || "").trim()) sy = uu;
            }
            if (sx < 0 || sy < 0) continue;
            var kx = padZero(sx + 1, 2), ky = padZero(sy + 1, 2);
            handled[kx] = true;
            handled[ky] = true;
            var rx = result[kx], ry = result[ky];
            var mn = "";
            if (rx && rx.isAlias && rx.mainName) mn = String(rx.mainName).trim();
            else if (ry && ry.isAlias && ry.mainName) mn = String(ry.mainName).trim();
            var mappedMain = mn ? (aliasToMainMap[mn] || idx.alias[mn] || mn) : "";
            var target = mn ? (idx.main[mn] || idx.main[mappedMain]) : null;
            if (target) {
                var arr = String(target.aliases || "").split("|");
                var merged = [];
                for (var mi = 0; mi < arr.length; mi++) {
                    var ss = String(arr[mi] || "").trim();
                    if (ss && merged.indexOf(ss) === -1) merged.push(ss);
                }
                var pm = String(pr.main || "").trim(), pa = String(pr.alias || "").trim();
                if (pm && merged.indexOf(pm) === -1) merged.push(pm);
                if (pa && merged.indexOf(pa) === -1) merged.push(pa);
                target.aliases = merged.join("|");
            } else {
                // 12-04：走统一建卡（usageCount=99 / genderAgeHistory / tempVoice，
                // 详见 _newRecord 注释），保证规则能无缝接手。
                var _n1 = _newRecord(
                    String(pr.main || "").trim(),
                    pr.gender,
                    pr.age,
                    String(pr.main || "").trim() + "|" + String(pr.alias || "").trim()
                );
                // 换声状态：取主名那一侧的结果（rx/ry 里哪个是主名就用哪个）
                if (rx && rx.tempVoice) _n1.tempVoice = String(rx.tempVoice);
                else if (ry && ry.tempVoice) _n1.tempVoice = String(ry.tempVoice);
                records.unshift(_n1);
            }
        }
        for (var i = 0; i < unknown.length; i++) {
            var u = unknown[i];
            var seq = padZero(i + 1, 2);
            if (handled[seq]) continue;
            var res = result[seq];
            var name = String(u.name || "").trim();
            if (!name) continue;
            // 已是别人的别名就不再参与合并，避免泛称呼把一串角色连起来
            if (idx.alias[name]) continue;
            var target = null;
            if (res && res.isAlias && res.mainName) {
                // 按当前内置朗读脚本：mainName 可能是主名，也可能是别名，
                // 通过 mainNameSet / aliasToMainMap 找到真正的主名记录。
                var aiMain = String(res.mainName || "").trim();
                var mappedMain = aliasToMainMap[aiMain] || idx.alias[aiMain] || aiMain;
                target = idx.main[aiMain] || idx.main[mappedMain];
            }
            if (target) {
                var aliasGender = String(u.gender || "").trim();
                var mainGender = String(target.gender || "").trim();
                if (aliasGender && mainGender && aliasGender.charAt(0) !== mainGender.charAt(0)) {
                    _log("【别名校验】" + name + " 性别(" + aliasGender + ")与主名性别(" + mainGender + ")不符，按新角色处理");
                    target = null;
                }
            }
            if (target) {
                var aliases = String(target.aliases || "").split("|");
                var found = false;
                for (var j = 0; j < aliases.length; j++) if (String(aliases[j] || "").trim() === name) found = true;
                if (!found) aliases.push(name);
                target.aliases = aliases.filter(function (s) { return String(s || "").trim() !== ""; }).join("|");
            } else {
                // 12-04：同上，走统一建卡。
                var _n2 = _newRecord(name, u.gender, u.age, name);
                if (u.tempVoice) _n2.tempVoice = String(u.tempVoice);
                records.unshift(_n2);
            }
        }
        // 本批姓名AI识别出来的角色统一置顶：
        // 已有角色、合并到主名的别名、新建角色都按本批出现顺序排到最前面。
        // 这样后续别名识别取前100条角色记录时，最近活跃角色不会被挤到后面。
        records = _reorderByBatch(records, batchNames);
        while (records.length > MAX_CHARACTER) records.pop();
        return JSON.stringify(records);
    } catch (e) {
        _log("别名结果解析失败: " + e);
        return recordsJson;
    }
}

function resolveRecordsTarget() {
    var cfg = _cfg();
    var raw = _readText(cfg.cunfangPath).trim();
    if (raw.charAt(0) === "\"") { try { raw = JSON.parse(raw); } catch (e) {} }
    raw = String(raw || "").trim();
    if (raw !== "" && raw === String(cfg.bookName || "").trim()) return cfg.characterRecordsPath;
    return cfg.shumingPath;
}

function buildAnalyzePrompt() {
    return "你是喜马拉雅听书软件中智能朗读功能的人声分配AI，任务是精准判断小说手稿中所有带【01】【02】序号标记的对话的说话人，每个序号对应一段对话。\n\n" +
        "你要具备下面的能力，中文小说说话人识别（专业名称为「对话归因/说话人归属识别」），核心是将小说中的对话精准匹配到对应人物：\n" +
        "1. 指代消解能力：人称代词（他/她）、身份代称（门主/师兄）、昵称与本名的精准对应，是该任务的核心难点，直接决定复杂场景的准确率；\n" +
        "2. 隐式对话识别能力：无“XX说/道”等明确提示词的连续对话，能否通过上下文语境、人物交替逻辑正确归因；\n" +
        "3. 中文小说语料适配度：对网文叙事习惯、对话格式、神态动作绑定话术的熟悉程度，避免把旁白和对话混淆、动作发出者与说话人错位；\n" +
        "4. 多人对话追踪能力：3人以上交叉对话的逻辑链维护，避免连续对话中出现说话人错位。\n" +
        "**【核心原则 - 最高优先级】**\n" +
        "1. 严禁将对话双引号“”**内部**提及的人名当作说话人，双引号内名字是「说话者谈论的其他人」，除非是本人自我介绍；\n" +
        "2. 示例：`张伟说：“别提了，都是为了王明那个项目。”` 中，说话人是**张伟**，绝非王明。\n" +
        "3. 连续对话中，说话人通常交替出现，若某角色连续多句对话，需检查是否有明确提示词（如“他接着说”）或上下文支持，避免错归为同一人。\n" +
        "4. 【多人同时说话】当一句话明确是多人同时说（如“张三和李四齐声说”“两人异口同声”“众人附和”“你一言我一语”），**只返回其中一个人的姓名**，不要返回“张三和李四”这类组合名字；\n" +
        "   - 优先返回地位更高、声音更强势、或在该场景中主导发言的那一个（发号施令者、带头说话者、长辈上级），确保能对应到已有角色；\n" +
        "   - 【严禁】返回含“和/与/、/及/跟/同”等连接词的组合人名，姓名必须是**单个具体人物**；\n" +
        "   - 这一句由这一个人代表朗读即可，其余人不必单独标注。\n" +
        "**【输出要求】**\n" +
        "1. 分析文本中所有带【01】【02】...【9999】序号标记的对话，每个序号对应一个结果，序号和对话一一对应，不能错位；**序号可能跳号（如只有 01、03 而没有 02），跳号是正常现象，必须按文本里出现的序号原样输出，严禁重排或补号；**\n" +
        "2. 返回严格的JSON格式，key为对话的序号（如'01'、'02'，必须和文本里的序号完全一致），value为对应角色信息；\n" +
        "3. name 的取值优先级（**必须按此顺序**，与朗读规则完全一致）：\n" +
        "   ① 上下文出现过的角色本名（含代称/关系称谓）；\n" +
        "   ② 说不清真名时，用能**区分此人**的特征称呼——如“年轻管家”“黑衣高个男子”“老太太”\n" +
        "      （这类特征称呼**优先于**群众标准名，不要图省事直接落到群众）；\n" +
        "   ③ 连特征都给不出时，才用群众/系统标准名：“群众男青年”“群众男中年”“群众男老年”\n" +
        "      “群众男童”“群众少女”“群众女青年”“群众女中年”“群众女老年”“群众女童”“系统”其中之一；\n" +
        "   **「群众」前缀只能加在上述标准年龄段词上**，严禁拼成“群众女佣”“群众侍卫”这类（那不是标准名）；\n" +
        "   - 【群众互相对话必须区分】当多个群众（无法确定身份的角色）之间互相对话、且性别年龄相同时，必须在名字后追加**甲/乙/丙/丁**加以区分（例如“群众男青年甲”“群众男青年乙”），确保对话交替中的每个群众都是不同的具体人物；**槽位只有甲乙丙丁四个**，超过四个时循环复用（第5个起回到甲），**严禁使用戊/己/庚及之后的天干地支**；严禁把互相对话的多个群众识别成同一个名字；\n" +
        "4. 必须包含文本中所有序号的对话结果，不能遗漏、不能多返回、不能少返回。\n" +
        "5. 输出前，请仔细核对每个序号对应的对话内容与上下文，确保说话人归属无误；如遇歧义，优先选择上下文中最合理的角色，并避免因序号相邻而误判。\n" +
        "6. **tempVoice**（与朗读规则同名字段）：仅当说话人处于**附身/夺舍/假扮/易容/变身/伪装**等声音临时改变的状态时，\n" +
        "   输出对应声音分组（女：女童/少女/女青年/女中年/女老年；男：男童/少年/男青年/男中年/男老年）；\n" +
        "   状态持续时每句都输出同一分组，平时与状态结束时输出空串。判不出时一律输出空串，不要省略该字段。\n" +
        "**【上文标注说明】**\n" +
        "【上文历史内容】里每句对话左引号前的「[某某]」是之前分析得到的说话人，不是小说原文，也不是对话序号。\n" +
        "如果方括号里的某个角色在本次【当前待分析对话内容】里继续说话，而这次正文给出了他的真实姓名，就在该序号的 name 里写真名，并额外返回 alias，值为上文方括号里那个名字；\n" +
        "否则照旧只返回 name/gender/age，不要返回 alias。输出仍只覆盖本次的【NN】序号。\n" +
        "输出格式示例：\n{\n  \"01\": {\n    \"name\": \"分析出的说话人姓名\",\n    \"gender\": \"性别（男/女/特殊）\",\n    \"age\": \"年龄分类（女性：女童/少女/女青年/女中年/女老年）；（男性：男童/少年/男青年/男中年/男老年）；（特殊：系统/旁白）\",\n    \"tempVoice\": \"仅附身/假扮/变身等临时状态时输出分组，平时输出空串\",\n    \"alias\": \"仅当 name 是上文某称呼的真名时填该称呼，否则省略此行\"\n  },\n  \"02\": { ... }\n}\n";
}
