const assert = require('node:assert/strict');

function resolveLanguage(question) {
    if (/\b(?:answer|respond|write|summarize|reply) in Chinese\b|\buse Chinese\b|(?:用|以)(?:简体)?中文(?:回答|作答|解释|说明|概括)/iu.test(question)) return 'zh';
    if (/\b(?:answer|respond|write|summarize|reply) in English\b|^in English\b|(?:用|以)英(?:文|语)(?:回答|作答|解释|说明|概括)/iu.test(question)) return 'en';
    const han = question.match(/\p{Script=Han}/gu)?.length ?? 0;
    const latin = question.match(/[a-z]+/gi)?.length ?? 0;
    assert(han || latin, 'Evaluation prompt needs a question with a determinable language');
    return han >= 3 && han >= latin * 0.35 ? 'zh' : 'en';
}

module.exports = {resolveLanguage};
