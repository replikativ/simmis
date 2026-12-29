// A person uses stock Git with a Memory, and an admin reviews the branch.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const {company, account, mcp, origin} = require('./company.cjs');

async function signIn(browser, file, hash = '') {
  const p = await browser.newPage({viewport:{width:1300,height:900}, permissions:['clipboard-read','clipboard-write']});
  p.setDefaultTimeout(15000);
  const {email, password} = account(file);
  await p.goto(origin + '/' + hash);
  await p.locator('#login-email').fill(email);
  await p.locator('#login-password').fill(password);
  await p.getByRole('button',{name:'Sign in',exact:true}).click();
  return p;
}

async function check() {
  const {TEAM, TEAM_FILES} = await company();
  const dir = fs.mkdtempSync(path.join(os.tmpdir(),'simmis-git-'));
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN});
  const git = (cwd, ...args) => execFileSync('sh', ['-c','git "$@" 2>&1','git',...args], {cwd, encoding:'utf8',
    env:{PATH:process.env.PATH, HOME:dir, GIT_CONFIG_NOSYSTEM:'1', GIT_TERMINAL_PROMPT:'0',
         GIT_AUTHOR_NAME:'Colleague', GIT_AUTHOR_EMAIL:'c@laptop.invalid',
         GIT_COMMITTER_NAME:'Colleague', GIT_COMMITTER_EMAIL:'c@laptop.invalid'}});
  try {
    const mine = await signIn(browser,'colleague.edn');
    const button = (p,name) => p.getByRole('button',{name,exact:true});
    await mine.locator('.shell-account').waitFor();
    await mine.goto(origin + '/?workspace=settings');
    await mine.getByLabel('Name of the token').fill('Laptop');
    await button(mine,'Create token').click();
    const token = await mine.getByLabel('Access token',{exact:true}).inputValue();
    assert.match(token,/^[\w-]{40,}$/);
    await button(mine,'Done').click();
    await mine.getByLabel('Access token',{exact:true}).waitFor({state:'hidden'});

    const {directory} = mcp([['rooms',{}]])[0];
    const address = directory.find(r => r.id === TEAM).memories.find(m => m.id === TEAM_FILES).git;
    git(dir,'clone','-q',origin.replace('//','//me:' + token + '@') + address,'work');
    const work = path.join(dir,'work');
    git(work,'checkout','-q','-b','opening-hours');
    fs.writeFileSync(path.join(work,'Opening hours.md'),'# Opening hours\n\nNine to five\n');
    fs.writeFileSync(path.join(work,'hours.py'),'OPEN = range(9, 17)\n');
    fs.writeFileSync(path.join(work,'shop.py'),'from hours import OPEN\n\n\ndef open_at(hour):\n    return hour in OPEN\n');
    git(work,'add','-A');
    git(work,'commit','-q','-m','Write down the opening hours');
    const link = git(work,'push','-q','origin','opening-hours').match(/(#proposal=\S+)/)[1];

    // The printed link leads through sign-in to the proposal.
    const admin = await signIn(browser,'account.edn',link);
    const page = admin.locator('.review-content');
    await page.getByRole('heading',{name:'Write down the opening hours'}).waitFor();
    await page.getByText('This merges cleanly').waitFor();
    assert.equal(await page.locator('.review-file').count(),3);
    await page.getByText('OPEN = range(9, 17)').waitFor();
    if (process.env.SIMMIS_SCREENSHOTS) await admin.screenshot({path:process.env.SIMMIS_SCREENSHOTS + '/proposal.png'});

    // A new version arrives while the page is open.
    fs.writeFileSync(path.join(work,'hours.py'),'OPEN = range(8, 17)\n');
    git(work,'commit','-q','-am','Open earlier');
    git(work,'push','-q','origin','opening-hours');
    await page.getByText('OPEN = range(8, 17)').waitFor();
    await button(page,'Version 1').click();
    await page.getByText('OPEN = range(9, 17)').waitFor();
    assert.ok(await button(page,'Accept').isDisabled());
    assert.equal(await page.getByRole('link',{name:'Open its files',exact:true}).count(),0,'an older version is only compared');
    await button(page,'Version 2').click();
    // The Memory as it would be with the branch. What one saves there is the next version.
    await page.locator('.review-index summary').click();
    await page.locator('.review-index').getByRole('link',{name:'hours.py',exact:true}).click();
    const files = admin.locator('.file-browser');
    await files.getByRole('note',{name:'In a proposal'}).getByText('Proposal · Write down the opening hours').waitFor();
    assert.match(new URL(admin.url()).searchParams.get('workspace'),/!in:[a-f0-9-]{36}\/!hours\.py$/);
    await admin.reload();
    const code = files.locator('.cm-content');
    await code.getByText('OPEN = range(8, 17)').waitFor();
    if (process.env.SIMMIS_SCREENSHOTS) await admin.screenshot({path:process.env.SIMMIS_SCREENSHOTS + '/proposed-file.png'});
    await code.click();
    await code.press('Control+End');
    await admin.keyboard.type('CLOSED = 13');
    await button(files,'Save').click();
    await files.getByText('Saved',{exact:true}).waitFor();
    await files.getByRole('link',{name:'Review',exact:true}).click();
    await button(page,'Version 3').waitFor();
    await page.getByText('CLOSED = 13').waitFor();
    git(work,'pull','-q','origin','opening-hours');
    assert.match(fs.readFileSync(path.join(work,'hours.py'),'utf8'),/CLOSED = 13/);
    await button(page,'Accept').click();
    await page.locator('.review-meta strong',{hasText:'Accepted'}).waitFor();
    git(work,'fetch','-q');
    assert.match(git(work,'branch','-r','--merged','origin/main'),/origin\/opening-hours/);
    await admin.getByRole('button',{name:'Back to proposals'}).click();
    await admin.locator('.proposal-link',{hasText:'Write down the opening hours'}).waitFor();
    if (process.env.SIMMIS_SCREENSHOTS) await admin.screenshot({path:process.env.SIMMIS_SCREENSHOTS + '/proposals.png'});

    // What still uses something that a proposal removes comes first.
    git(work,'checkout','-q','-b','rename','origin/main');
    fs.writeFileSync(path.join(work,'hours.py'),'HOURS = range(8, 17)\n');
    git(work,'commit','-q','-am','Rename the opening hours');
    git(work,'push','-q','origin','rename');
    await admin.locator('.proposal-link',{hasText:'Rename the opening hours'}).click();
    await page.getByText('1 still uses something removed').or(page.getByText('2 still use something removed')).waitFor();
    await page.getByText('open_at uses OPEN').waitFor();
    await page.locator('.review-file .file-effects',{hasText:'Removes OPEN'}).waitFor();
    if (process.env.SIMMIS_SCREENSHOTS) await admin.screenshot({path:process.env.SIMMIS_SCREENSHOTS + '/effects.png'});

    // An admin allows programs, then the owner chooses them for the room.
    await admin.goto(origin + '/?workspace=organization');
    await admin.getByRole('heading',{name:'Programs'}).waitFor();
    if (await button(admin,'Allow programs · all rooms').count()) {
      admin.once('dialog', d => d.accept());
      await button(admin,'Allow programs · all rooms').click();
      await button(admin,'Stop programs · all rooms').waitFor();
      if (process.env.SIMMIS_SCREENSHOTS) await admin.screenshot({path:process.env.SIMMIS_SCREENSHOTS + '/programs.png',fullPage:true});
      await admin.goto(origin + '/?workspace=room.' + TEAM);
      await button(admin,'Room settings').click();
      const python = admin.getByLabel('Python',{exact:true});
      await python.click();
      await admin.locator('.settings-check input[type=checkbox]:checked:enabled').waitFor();
      // Packages unless the owner chooses, and the choice shows what came back from the server.
      const reaches = name => admin.locator('.settings-check',{hasText:name}).locator('input:checked:enabled');
      await reaches('Packages from PyPI and npm').waitFor();
      await admin.getByLabel('Nothing',{exact:true}).click();
      await reaches('Nothing').waitFor();
      await admin.getByLabel('Packages from PyPI and npm',{exact:true}).click();
      await reaches('Packages from PyPI and npm').waitFor();
      if (process.env.SIMMIS_SCREENSHOTS) { await python.scrollIntoViewIfNeeded(); await admin.screenshot({path:process.env.SIMMIS_SCREENSHOTS + '/room-programs.png'}); }
    }

    // Use synthetic values only. Never submit a GitHub request in this test.
    const connections = () => mcp([['rooms',{}]],true)[0].settings.personal.github;
    if (process.env.SIMMIS_CREDENTIAL_KEY_FILE) {
      await admin.goto(origin + '/?workspace=settings');
      await admin.getByLabel('GitHub connection name').fill('Work');
      const field = admin.getByLabel('GitHub token',{exact:true});
      await field.fill('github_pat_' + 'a'.repeat(40));
      await button(admin,'Add GitHub connection').click();
      await admin.getByLabel('Replacement token for Work').waitFor();
      assert.equal(await field.inputValue(),'');
      const [first] = connections();
      assert.deepEqual(Object.keys(first).sort(),['id','name','revision']);
      assert.deepEqual(mcp([['rooms',{}]])[0].settings.personal.github,[]);
      await admin.getByLabel('Replacement token for Work').fill('github_pat_' + 'b'.repeat(40));
      await button(admin,'Replace token').click();
      await admin.getByText(/GitHub connections updated/).waitFor();
      const [next] = connections();
      assert.equal(first.id,next.id);
      assert.notEqual(first.revision,next.revision);
    }

    // The owner can start a public import in an empty standalone Memory.
    // Opening settings alone must leave the preview idle and keep the operator setup available.
    await admin.getByText('+ Add memory',{exact:true}).click();
    await admin.getByLabel('Memory name',{exact:true}).fill('Imported project');
    await button(admin,'Create Memory').click();
    await admin.getByRole('link',{name:'Imported project',exact:true}).click();
    await button(admin,'Memory settings').click();
    await admin.getByLabel('GitHub repository URL').waitFor();
    assert.equal(await admin.getByLabel('Branch (optional)',{exact:true}).inputValue(),'');
    if (process.env.SIMMIS_CREDENTIAL_KEY_FILE) {
      const access = admin.getByLabel('GitHub access');
      assert.equal(await access.inputValue(),'');
      await access.selectOption({label:'Personal · Work'});
      assert.equal(await access.inputValue(),connections()[0].revision);
    }
    const after = admin.getByLabel('After import');
    assert.equal(await after.inputValue(),'once');
    await after.selectOption('keep');
    assert.equal(await after.inputValue(),'keep');
    await button(admin,'Preview import').waitFor();
    assert.equal(await button(admin,'Preview push').count(),0);
    await admin.getByText('Git synchronization',{exact:true}).click();
    await admin.getByText(/Ask the server operator to configure an upstream/).waitFor();

    if (process.env.SIMMIS_CREDENTIAL_KEY_FILE) {
      await admin.goto(origin + '/?workspace=settings');
      admin.once('dialog', d => d.accept());
      await button(admin,'Remove connection').click();
      await button(admin,'Remove connection').waitFor({state:'hidden'});
      assert.deepEqual(connections(),[]);
    }

    // The colleague ends the token.
    mine.on('dialog', d => d.accept());
    await button(mine,'Revoke · Laptop').click();
    await button(mine,'Revoke · Laptop').waitFor({state:'hidden'});
    if (process.env.SIMMIS_SCREENSHOTS) await mine.screenshot({path:process.env.SIMMIS_SCREENSHOTS + '/settings.png'});
    assert.throws(() => git(work,'fetch'));
  } finally {
    await browser.close();
    fs.rmSync(dir,{recursive:true,force:true});
  }
  console.log('Clone, push, review, new version and acceptance with stock Git passed');
}

module.exports = check;
if (require.main === module) check().catch(e => {console.error(e); process.exit(1);});
