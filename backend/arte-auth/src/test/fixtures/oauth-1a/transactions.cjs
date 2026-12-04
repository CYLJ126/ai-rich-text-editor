// Runs only against the Docker database and loopback HTTPS issuer from the 1A fixture.
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {createHash, createPublicKey, randomBytes, verify} = require('node:crypto');
const {readFileSync} = require('node:fs');
const {resolve} = require('node:path');
const {changePassword} = require('./site-account.cjs');

const origin = new URL(process.env.ARTE_PROBE_ORIGIN);
const callback = new URL(process.env.ARTE_PROBE_CALLBACK);
const resource = new URL(process.env.ARTE_PROBE_RESOURCE);
const account = JSON.parse(readFileSync(process.env.ARTE_PROBE_ARTE_LOGIN, 'utf8'));
const database = process.env.ARTE_TEST_DB;
const client = process.env.ARTE_PROBE_CLIENT_ID;
const scope = 'mcp:article:read';
const {chromium} = require(resolve(process.env.INSPECTOR_DIR, 'clients/web/node_modules/playwright'));
assert.equal(origin.hostname, '127.0.0.1');
assert.equal(origin.protocol, 'https:');
assert.equal(resource.origin, origin.origin);
assert.equal(callback.hostname, '127.0.0.1');
assert.match(database, /^arte-oauth-1a-[a-z0-9]+-db$/);
assert.match(client, /^[a-z0-9-]+$/);

function sql(statement) {
  return execFileSync('docker', ['exec', '-i', database, 'sh', '-c',
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -N -B -uroot "$MYSQL_DATABASE"'],
  {input: statement + '\n', encoding: 'utf8', timeout: 12000}).trim();
}

function quote(value) {
  assert.match(value, /^[A-Za-z0-9_=-]+$/);
  return "'" + value + "'";
}

const digest = code => createHash('sha256').update(code).digest('hex');
function record(code) {
  const value = sql(`SELECT g.grant_id, g.state, a.access_token_value IS NOT NULL, COALESCE(g.revoke_reason,'-')
    FROM arte_oauth_grant g JOIN oauth2_authorization a ON a.id=g.authorization_id WHERE g.code_digest=${quote(digest(code))}`);
  assert.ok(value, 'expected an associated framework and business record');
  return value.split('\t');
}

function start(overrides) {
  const verifier = randomBytes(40).toString('base64url');
  const url = new URL('/oauth2/authorize', origin);
  const state = randomBytes(18).toString('base64url');
  url.search = new URLSearchParams({response_type: 'code', client_id: client, redirect_uri: callback.href,
    resource: resource.href, scope, state, code_challenge_method: 'S256',
    code_challenge: createHash('sha256').update(verifier).digest('base64url'), ...overrides});
  return {url, state, verifier};
}

async function openConsent(page, options = {}) {
  const request = start(options.overrides);
  await page.goto(request.url.href, {timeout: 10000});
  if (new URL(page.url()).pathname === '/oauth2/login') {
    await page.getByLabel('账号').fill(account.username);
    await page.getByLabel('密码').fill(options.password ?? account.password);
    await page.getByRole('button', {name: '登录'}).click();
  }
  await page.waitForURL(value => value.pathname === '/oauth2/consent', {timeout: 10000});
  return {...request, consentState: new URL(page.url()).searchParams.get('state'),
    csrf: await page.locator('input[name="_csrf"]').getAttribute('value')};
}

async function consent(page, request, overrides = {}) {
  const form = {client_id: client, state: request.consentState, _csrf: request.csrf,
    scope, workspace: account.workspace, ...overrides};
  if (!form.scope) delete form.scope;
  return page.request.post(new URL('/oauth2/authorize', origin).href, {maxRedirects: 0,
    form});
}

async function authorize(page) {
  const request = await openConsent(page);
  return readCode(await consent(page, request), request);
}

function readCode(response, request) {
  assert.equal(response.status(), 303, 'consent callback status');
  const target = new URL(response.headers().location);
  assert.equal(target.origin + target.pathname, callback.href);
  assert.equal(target.searchParams.get('iss'), origin.origin);
  assert.equal(target.searchParams.get('state'), request.state);
  const code = target.searchParams.get('code');
  assert.ok(code, 'consent callback code');
  return {code, verifier: request.verifier};
}

async function token(request, overrides = {}) {
  const response = await fetch(new URL('/oauth2/token', origin), {method: 'POST', redirect: 'manual',
    body: new URLSearchParams({grant_type: 'authorization_code', client_id: client, code: request.code,
      redirect_uri: callback.href, code_verifier: request.verifier, resource: resource.href, ...overrides}),
    signal: AbortSignal.timeout(10000)});
  const body = await response.text();
  let json;
  try {
    json = JSON.parse(body);
  } catch {
    throw new Error('Expected an OAuth JSON response, received HTTP ' + response.status);
  }
  return {status: response.status, json};
}

function checkError(response, error) {
  assert.equal(response.status, 400);
  assert.equal(response.json.error, error);
  assert.ok(!response.json.access_token);
}

async function main() {
  const metadata = await (await fetch(new URL('/.well-known/oauth-authorization-server', origin))).json();
  assert.equal(metadata.issuer, origin.origin);
  assert.deepEqual(metadata.grant_types_supported, ['authorization_code']);
  assert.deepEqual(metadata.token_endpoint_auth_methods_supported, ['none']);
  assert.deepEqual(metadata.code_challenge_methods_supported, ['S256']);
  assert.ok(metadata.authorization_response_iss_parameter_supported);
  assert.equal(metadata.revocation_endpoint, undefined);
  const jwk = (await (await fetch(metadata.jwks_uri)).json()).keys[0];
  assert.equal(jwk.d, undefined, 'JWKS must contain no private key');

  const browser = await chromium.launch({executablePath: process.env.ARTE_PROBE_BROWSER
    ?? '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    args: ['--disable-background-networking', '--ignore-certificate-errors-spki-list=' + process.env.ARTE_PROBE_CERT_SPKI]});
  try {
    const context = await browser.newContext({ignoreHTTPSErrors: true});
    await context.route('**/*', route => new URL(route.request().url()).origin === origin.origin ? route.continue() : route.abort());
    const page = await context.newPage();
    const badCallback = start({redirect_uri: callback.href.replace(/:\d+\/oauth/, ':9/oauth')});
    assert.equal((await page.request.get(badCallback.url.href, {maxRedirects: 0})).status(), 400, 'wrong loopback callback');
    const badResource = start({resource: origin.origin + '/wrong'});
    assert.equal((await page.request.get(badResource.url.href, {maxRedirects: 0})).status(), 400, 'wrong resource');
    const noS256 = start({code_challenge_method: 'plain'});
    const badProof = await page.request.get(noS256.url.href, {maxRedirects: 0});
    assert.ok([400, 303].includes(badProof.status()), 'plain PKCE must fail');
    if (badProof.status() === 303) {
      const failure = new URL(badProof.headers().location);
      assert.equal(failure.origin + failure.pathname, callback.href);
      assert.equal(failure.searchParams.get('error'), 'invalid_request');
    }

    const browserLogin = await openConsent(page);
    const cookies = await context.cookies(origin.origin + '/oauth2/consent');
    const session = cookies.find(cookie => cookie.name === 'ARTE_AUTH_SESSION');
    assert.ok(session.secure && session.httpOnly);
    assert.equal(session.path, '/oauth2');
    assert.equal(session.sameSite, 'Lax');
    assert.equal((await consent(page, browserLogin, {_csrf: ''})).status(), 403);
    assert.equal((await consent(page, browserLogin, {workspace: 'outside-membership'})).status(), 400);

    sql(`CREATE TRIGGER s9_fail_consent BEFORE INSERT ON arte_oauth_grant FOR EACH ROW
         SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated grant insert failure';`);
    try {
      assert.equal((await consent(page, browserLogin)).status(), 503);
      assert.equal(sql(`SELECT authorization_code_value IS NULL FROM oauth2_authorization WHERE state=${quote(browserLogin.consentState)}`), '1');
    } finally {
      sql('DROP TRIGGER s9_fail_consent;');
    }
    const first = readCode(await consent(page, browserLogin), browserLogin);
    assert.equal((await consent(page, browserLogin)).status(), 400, 'consent state is one-use');
    const [grantId, pending, before] = record(first.code);
    assert.equal(pending, 'PENDING');
    assert.equal(before, '0');
    checkError(await token(first, {code_verifier: randomBytes(40).toString('base64url')}), 'invalid_grant');
    checkError(await token(first, {redirect_uri: callback.href + '/bad'}), 'invalid_grant');
    checkError(await token(first, {resource: origin.origin + '/wrong'}), 'invalid_target');
    assert.equal(record(first.code)[1], 'PENDING');

    sql(`CREATE TRIGGER s9_fail_activation BEFORE UPDATE ON arte_oauth_grant FOR EACH ROW
         SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='isolated grant activation failure';`);
    try {
      checkError(await token(first), 'server_error');
      assert.deepEqual(record(first.code), [grantId, 'PENDING', '0', '-']);
    } finally {
      sql('DROP TRIGGER s9_fail_activation;');
    }
    const issued = await token(first);
    assert.equal(issued.status, 200, 'retry after rolled-back exchange');
    assert.deepEqual(record(first.code), [grantId, 'ACTIVE', '1', '-']);
    assert.equal(issued.json.refresh_token, undefined);
    const [h, c, s] = issued.json.access_token.split('.');
    const header = JSON.parse(Buffer.from(h, 'base64url'));
    const claims = JSON.parse(Buffer.from(c, 'base64url'));
    assert.ok(verify('RSA-SHA256', Buffer.from(h + '.' + c), createPublicKey({key: jwk, format: 'jwk'}), Buffer.from(s, 'base64url')));
    assert.equal(header.typ, 'at+jwt');
    assert.equal(header.alg, 'RS256');
    assert.equal(header.kid, jwk.kid);
    assert.equal(claims.iss, origin.origin);
    assert.deepEqual([claims.aud].flat(), [resource.href]);
    assert.equal(claims.client_id, client);
    assert.equal(claims.arte_grant_id, grantId);
    assert.equal(claims.scope, scope);
    assert.equal(claims.exp - claims.iat, 300);
    assert.ok(claims.jti);
    assert.equal(claims.sub, sql(`SELECT subject_id FROM arte_oauth_grant WHERE grant_id=${quote(grantId)}`));

    const deniedRequest = await openConsent(page);
    const denied = await consent(page, deniedRequest, {scope: ''});
    assert.equal(denied.status(), 303);
    assert.equal(new URL(denied.headers().location).searchParams.get('error'), 'access_denied');
    assert.equal(record(first.code)[1], 'ACTIVE', 'denying a new authorization preserves independent grants');

    const concurrent = await authorize(page);
    const racing = await Promise.all([token(concurrent), token(concurrent)]);
    assert.deepEqual(racing.map(item => item.status).sort(), [200, 400]);
    assert.equal(record(concurrent.code)[1], 'REVOKED');
    assert.equal(record(concurrent.code)[3], 'code_replay');
    assert.ok((await token(concurrent)).status >= 400);

    // A successful response may be discarded by the client. The committed code remains spent.
    const lost = await authorize(page);
    const response = await fetch(metadata.token_endpoint, {method: 'POST', body: new URLSearchParams({grant_type: 'authorization_code',
      client_id: client, code: lost.code, redirect_uri: callback.href, code_verifier: lost.verifier, resource: resource.href})});
    assert.equal(response.status, 200);
    await response.body.cancel();
    checkError(await token(lost), 'invalid_grant');
    assert.equal(record(lost.code)[1], 'REVOKED');

    await page.goto(new URL('/oauth2/grants', origin).href);
    const csrf = await page.locator('input[name="_csrf"]').first().getAttribute('value');
    const revoke = grant => page.request.post(new URL('/oauth2/grants/revoke', origin).href,
      {maxRedirects: 0, form: {_csrf: csrf, grant}});
    const pendingRevocation = await authorize(page);
    assert.equal((await revoke(record(pendingRevocation.code)[0])).status(), 303);
    checkError(await token(pendingRevocation), 'invalid_grant');
    assert.equal((await revoke(grantId)).status(), 303);
    assert.equal(record(first.code)[3], 'user_revoked');

    const revocationRace = await authorize(page);
    const revocationId = record(revocationRace.code)[0];
    const [racedRevoke, racedExchange] = await Promise.all([revoke(revocationId), token(revocationRace)]);
    assert.equal(racedRevoke.status(), 303);
    assert.ok([200, 400].includes(racedExchange.status));
    assert.equal(record(revocationRace.code)[1], 'REVOKED');
    checkError(await token(revocationRace), 'invalid_grant');

    const expired = await authorize(page);
    sql(`UPDATE oauth2_authorization SET authorization_code_issued_at = CURRENT_TIMESTAMP - INTERVAL 61 SECOND,
           authorization_code_expires_at = CURRENT_TIMESTAMP - INTERVAL 1 SECOND
         WHERE id = (SELECT authorization_id FROM arte_oauth_grant WHERE code_digest=${quote(digest(expired.code))});`);
    checkError(await token(expired), 'invalid_grant');
    assert.equal(record(expired.code)[2], '0');

    const disabled = await authorize(page);
    sql(`UPDATE arte_oauth_client_state SET enabled=false, disable_epoch=disable_epoch+1 WHERE client_id=${quote(client)};
         UPDATE arte_oauth_client_state SET enabled=true WHERE client_id=${quote(client)};`);
    checkError(await token(disabled), 'invalid_grant');
    assert.equal(record(disabled.code)[3], 'authority_changed');
    assert.equal((await token(await authorize(page))).status, 200);

    const changedMember = await authorize(page);
    sql(`UPDATE arte_platform_workspace_member SET state=1 WHERE subject_id=${quote(claims.sub)} AND workspace_id=${quote(account.workspace)};
         UPDATE arte_platform_workspace_member SET state=0, generation=generation+1
         WHERE subject_id=${quote(claims.sub)} AND workspace_id=${quote(account.workspace)};`);
    checkError(await token(changedMember), 'invalid_grant');

    const stale = await authorize(page);
    const staleConsent = await openConsent(page);
    account.password = await changePassword(account);
    assert.equal((await consent(page, staleConsent)).status(), 401);
    checkError(await token(stale), 'invalid_grant');
    assert.equal(record(stale.code)[3], 'authority_changed');
    assert.equal((await token(await authorize(page))).status, 200);

    const renamed = await authorize(page);
    const beforeRename = account.username;
    const afterRename = beforeRename + '-renamed';
    sql(`UPDATE arte_rbac_user SET user_name=${quote(afterRename)} WHERE user_name=${quote(beforeRename)};`);
    try {
      const after = await token(renamed);
      assert.equal(after.status, 200);
      assert.equal(JSON.parse(Buffer.from(after.json.access_token.split('.')[1], 'base64url')).sub, claims.sub);
    } finally {
      sql(`UPDATE arte_rbac_user SET user_name=${quote(beforeRename)} WHERE user_name=${quote(afterRename)};`);
    }

    const disabledAccount = await authorize(page);
    sql(`UPDATE arte_rbac_user SET status='3', security_epoch=security_epoch+1 WHERE user_name=${quote(account.username)};
         UPDATE arte_rbac_user SET status='1', security_epoch=security_epoch+1 WHERE user_name=${quote(account.username)};`);
    checkError(await token(disabledAccount), 'invalid_grant');
    assert.equal(record(disabledAccount.code)[3], 'authority_changed');
    await context.clearCookies();

    const wrongBirth = await authorize(page);
    sql(`UPDATE arte_platform_principal_identity SET external_created_at=external_created_at + INTERVAL 1 SECOND
         WHERE subject_id=${quote(claims.sub)};`);
    try {
      checkError(await token(wrongBirth), 'invalid_grant');
    } finally {
      sql(`UPDATE arte_platform_principal_identity SET external_created_at=external_created_at - INTERVAL 1 SECOND
           WHERE subject_id=${quote(claims.sub)};`);
    }

    await context.clearCookies();
    const beforeRestart = await authorize(page);
    execFileSync('docker', ['restart', database.replace(/-db$/, '-auth')], {timeout: 15000, stdio: 'ignore'});
    let restarted = false;
    for (let attempt = 0; attempt < 20; attempt++) {
      try {
        if ((await fetch(new URL('/.well-known/oauth-authorization-server', origin),
          {signal: AbortSignal.timeout(1000)})).ok) {
          restarted = true;
          break;
        }
      } catch (error) {
        if (!(error instanceof TypeError) && error.name !== 'TimeoutError') throw error;
      }
      await new Promise(resolve => setTimeout(resolve, 500));
    }
    assert.ok(restarted, 'authorization service must become ready after restart');
    assert.equal((await token(beforeRestart)).status, 200);
    assert.equal(record(beforeRestart.code)[1], 'ACTIVE');
    console.log(JSON.stringify({discovery: true, exactCallback: true, cookieAndCsrf: true, wrongWorkspace: true,
      pkceAndResource: true, consentRollback: true, exchangeRollback: true, jwtClaimsAndSignature: true, denial: true,
      concurrentExchange: [200, 400], replayRevoked: true, discardedSuccess: true, ownerRevocation: true,
      revocationRace: true, expiredCode: true, clientGeneration: true, membershipGeneration: true,
      sitePasswordChangeAndSession: true, stableSubjectAfterRename: true, accountDisableRestore: true,
      accountBirthMismatch: true, storedCodeSurvivesRestart: true}));
  } finally {
    await browser.close();
  }
}

main().catch(error => {
  console.error(error.message.replace(/https?:\/\/[^\s"<>]+/g, '[loopback URL]'));
  const callSite = error.stack?.split('\n').find(line => /at (async )?main/.test(line));
  if (callSite) console.error(callSite.trim());
  process.exitCode = 1;
});
