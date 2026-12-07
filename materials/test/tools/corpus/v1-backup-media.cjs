const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {local, manifestPath, base, read, root, digest, login, request, saveLocal} = require('./v1-import-articles.cjs');
const back = path.join(local, 'backups');
const cutoff = process.argv[2];
assert(/^arte_test_set-v1-frozen-baseline-\d{8}T\d{6}Z\.sql\.json$/.test(cutoff));
const database = path.join(back, cutoff);
const archive = path.join(back, cutoff.replace('.sql.json', '-media.zip'));
const dir = fs.mkdtempSync(path.join(back, '.media-'));
const fixture = read(path.join(local, 'v1-article-fixtures.json'))['ARTE-V1-009'];
const article = read(manifestPath).articles.find(a => a.ref === 'ARTE-V1-009');
const sqlString = value => {
    assert(/^[A-Za-z0-9_.-]+$/.test(value));
    return "'" + value + "'";
};
const prefix = base + '/article/attachments/read?';

async function main() {
    let token;
    try {
        token = await login('U1');
        const rows = [];
        const commands = ['-- Apply only to an isolated restored copy of the matching v1 frozen dump.', 'START TRANSACTION;'];
        const data = path.join(dir, 'media');
        fs.mkdirSync(data, {mode: 0o700});
        for (const attachment of Object.values(fixture.attachments)) {
            const args = new URLSearchParams({
                tenantId: article.tenant_id, workspaceId: article.workspace_id,
                id: attachment.id, articleId: article.article_id, revision: String(article.revision_no)
            });
            const response = await fetch(prefix + args, {
                headers: {Authorization: 'Bearer ' + token},
                signal: AbortSignal.timeout(20000)
            });
            assert.equal(response.status, 200);
            const binary = Buffer.from(await response.arrayBuffer());
            assert.equal(digest(binary), attachment.sha256);
            const filename = attachment.id + '-' + attachment.file;
            fs.writeFileSync(path.join(data, filename), binary, {mode: 0o600});
            rows.push({
                id: attachment.id, sha256: attachment.sha256, byte_size: binary.length, filename: 'media/' + filename,
                article: article.article_id, tenant: article.tenant_id, workspace: article.workspace_id
            });
            commands.push(
                'UPDATE arte_article_attachment SET payload=0x' + binary.toString('hex') +
                ", storage_state='LOCAL', storage_retry_at=NULL WHERE id=" + sqlString(attachment.id) +
                ' AND tenant_id=' + sqlString(article.tenant_id) + ' AND workspace_id=' + sqlString(article.workspace_id) +
                ' AND digest=' + sqlString(attachment.sha256) + ' AND byte_size=' + binary.length +
                " AND state='READY' AND storage_state='EXTERNAL' AND payload IS NULL;"
            );
        }
        assert.equal(rows.length, 4);
        commands.push('COMMIT;', '');
        saveLocal(path.join(dir, 'manifest.json'), {
            purpose: 'Restore external media bytes from the v1 MySQL snapshot',
            media: rows
        });
        fs.writeFileSync(path.join(dir, 'restore-inline.sql'), commands.join('\n'), {mode: 0o600});
        fs.writeFileSync(path.join(dir, 'README.md'), '仅在独立恢复库导入匹配的 v1 冻结 SQL dump 后执行 restore-inline.sql。脚本按附件 ID、租户、空间、字节数、摘要及存储状态匹配，将对象存储中的四个合成文件以数据库本地存储方式复原。\n', {mode: 0o600});
        assert(!fs.existsSync(archive));
        execFileSync('zip', ['-qr', archive, '.'], {cwd: dir, stdio: 'ignore'});
        fs.chmodSync(archive, 0o600);
        const metadata = read(database);
        metadata.media_archive = {
            file: path.basename(archive),
            sha256: digest(fs.readFileSync(archive)),
            attachments: rows.length
        };
        saveLocal(database, metadata);
        console.log(path.basename(archive), metadata.media_archive.sha256, rows.length, 'media objects');
    } finally {
        if (token) await request('/auth/logout', {}, token).catch(() => {
        });
        fs.rmSync(dir, {recursive: true, force: true});
    }
}

main().catch(e => {
    console.error(e.message);
    process.exitCode = 1
});
