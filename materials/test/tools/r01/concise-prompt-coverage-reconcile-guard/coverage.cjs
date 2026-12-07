const {
    templates,
    candidates,
    buildPrompt,
    applyCoverage: applyModelSelection
} = require('../concise-prompt-coverage-reconcile-v3/coverage.cjs');
const {sourceSentences} = require('../concise-prompt-evidence-selection/verifier.cjs');

const citationPattern = /\[citationId:[a-f0-9]{64}\]/gui;
const requestedComparison = /(?:比较|对比)两组[^。！？，？；;]{0,24}(?:结果|读数|测量值)/u;
const measurement = /^\s*([\p{Script=Han}A-Za-z]{1,12}组)(?:\s*(?:平均|为|测得))*\s*([+-]?\d+(?:\.\d+)?)\s*(毫克|千克|克|毫米|厘米|公里|米|毫升|升|毫秒|秒|百分比|%|kg|mg|g|mm|cm|km|ml|mL|ms|m|L|s)[。\s]*$/u;
const differenceTopic = /[“「]([^”」]{2,24})[”」]\s*(?:和|与|跟|及)\s*([^，、；。]{2,16}?)(?:的)?(?:区别|差别)/u;
const sufficientDistinction = /^.+?(?:不代表|不等于|并不意味着|不意味着)([^。！？；]+)[。！？]$/u;
const limitedToRecording = /(?:只|仅)(?:能|允许)?(?:记录|登记)(?:问题|异常|待办)/u;
const mayProceed = /(?:可以|允许|可)(?:直接|先|继续)(?:完成|处理|写入|发布|提交|执行|办理)/u;

function exactPairedResult(candidate, question, checked, sourceTexts, locale) {
    if (locale !== 'zh' || !requestedComparison.test(question) || !checked.includes('[citationId:' + candidate.citationId + ']')) return false;
    const source = sourceTexts[candidate.citationId];
    if (/适用范围(?:为|是)|(?:只|仅)适用于/u.test(source)) return false;
    const parts = candidate.quote.split(/[，、；]/u).map(part => measurement.exec(part));
    if (parts.length !== 2 || parts.some(part => !part)) return false;
    const [[, firstLabel, firstValue, unit], [, otherLabel, otherValue, otherUnit]] = parts;
    if (firstLabel === otherLabel || unit !== otherUnit) return false;
    const normalizedAnswer = checked.replace(citationPattern, '').replace(/\s/gu, '');
    return !normalizedAnswer.includes(firstValue + unit) || !normalizedAnswer.includes(otherValue + unit);
}

function directlyResolvedDistinction(note, question, verifiedSentences) {
    const comparison = differenceTopic.exec(note.text);
    if (!comparison) return false;
    const [, first, other] = comparison;
    const compared = other.trim();
    if (!question.includes(first) || !question.includes(compared) || !verifiedSentences.some(sentence => sentence.includes(compared))) return false;
    const firstTerms = first.replace(/[被已的\s]/gu, '');
    return verifiedSentences.some(sentence => {
        const distinction = sufficientDistinction.exec(sentence);
        const predicate = distinction?.[1].trim();
        if (!predicate) return false;
        const sharedAction = firstTerms.slice(-2);
        return sharedAction.length === 2 && predicate.endsWith(sharedAction);
    });
}

function applyCoverage(raw, question, draft, checked, sourceTexts, locale) {
    let parsed;
    try {
        const fence = raw?.trim().match(/^```(?:json)?\s*([\s\S]+?)\s*```$/iu);
        parsed = JSON.parse(fence?.[1] ?? raw);
    } catch {
        return applyModelSelection(raw, question, draft, checked, sourceTexts, locale);
    }
    if (!Array.isArray(parsed.addQuotes) || !Array.isArray(parsed.keepGaps)) {
        return applyModelSelection(raw, question, draft, checked, sourceTexts, locale);
    }
    const {exact, gaps} = candidates(locale, question, draft, checked, sourceTexts);
    const providedSentences = new Set(Object.values(sourceTexts).flatMap(source => [...sourceSentences(source, locale)]));
    const verifiedSentences = [...sourceSentences(checked.replace(citationPattern, ''), locale)].filter(sentence => providedSentences.has(sentence));
    const resultCandidates = exact.filter(candidate => exactPairedResult(candidate, question, checked, sourceTexts, locale));
    const pairedResult = resultCandidates.length === 1 ? resultCandidates[0] : null;
    const answerIsLimited = locale === 'zh' && verifiedSentences.some(sentence => limitedToRecording.test(sentence));
    const blockedScope = answerIsLimited ? exact.filter(candidate => mayProceed.test(candidate.quote)
        && !limitedToRecording.test(candidate.quote)).map(candidate => candidate.key) : [];
    const blockedGaps = locale === 'zh' ? gaps.filter(note => directlyResolvedDistinction(note, question, verifiedSentences)).map(note => note.key) : [];
    const addQuotes = [...new Set([...parsed.addQuotes, ...(pairedResult ? [pairedResult.key] : [])])].filter(key => !blockedScope.includes(key));
    const keepGaps = parsed.keepGaps.filter(key => !blockedGaps.includes(key));
    const decision = applyModelSelection(JSON.stringify({
        addQuotes,
        keepGaps
    }), question, draft, checked, sourceTexts, locale);
    return {
        ...decision, local_checks: {
            restored_paired_result: pairedResult?.key ?? null,
            dropped_conflicting_gaps: parsed.keepGaps.filter(key => blockedGaps.includes(key)),
            dropped_conflicting_scope: parsed.addQuotes.filter(key => blockedScope.includes(key)),
        }
    };
}

module.exports = {templates, candidates, buildPrompt, applyCoverage};
