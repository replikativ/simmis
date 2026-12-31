// The company of runtime/test/is/simm/desktop/work_test.clj in the desktop, after its work is done.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const {origin, account} = require('./company.cjs');
const errors = [];

async function signIn(browser, file) {
  const page = await browser.newPage({viewport:{width:1420, height:980}});
  page.setDefaultTimeout(20000);
  page.on('pageerror', e => errors.push(e.message));
  // Spindel catches rendering errors before they can reach pageerror.
  page.on('console', m => {if (/:render\/error|::addr-collision/.test(m.text())) errors.push(m.text().slice(0,260));});
  const {email, password} = account(file);
  await page.goto(origin + '/?workspace=inbox');
  await page.locator('#login-email').fill(email);
  await page.locator('#login-password').fill(password);
  await page.locator('#login-password').press('Enter');
  await page.getByText('Online',{exact:true}).waitFor();
  return page;
}

const perspective = (page, name) => page.getByRole('link',{name, exact:true}).click();
const button = (page, name) => page.getByRole('button',{name, exact:true}).first();
const link = kind => page => page.locator(`a.nav-item[href*="workspace=${kind}."]`).filter({hasText:'Launch'}).first();
const room = link('room'), memory = link('memory');

async function search(page, words) {
  await page.getByPlaceholder('Search · Enter for all').fill(words);
  await page.getByPlaceholder('Search · Enter for all').press('Enter');
  await page.getByRole('heading',{name:'Search · ' + words}).waitFor();
}

// The rows of the table of a type, each with what stands in its cells after the name of the record.
async function table(page, type, rows) {
  await memory(page).click();
  await button(page,'Types').click();
  await button(page,type).click();
  await page.getByRole('columnheader',{name:new RegExp('^' + type + ' ·')}).first().waitFor();
  const shown = () => page.locator('table tbody tr').evaluateAll(all => all.map(r => [...r.cells].slice(1).map(c => c.innerText.trim())));
  for (let n = 0; n < 40 && (await shown()).length !== rows; n++) await page.waitForTimeout(250);
  return shown();
}
const day = /^\d{4}-\d\d-\d\d$/;
const loans = async page => (await table(page,'Loan',2)).map(([from,until,returned,tool,to]) => {
  assert.match(from, day); assert.match(until, day);
  return [tool, to, day.test(returned) ? 'back' : returned || 'out'];
}).sort();

async function reviewEvent(page) {
  const card = page.getByRole('group', {name:'Room calendar entry'});
  await card.getByLabel('Event title').fill('Budget review');
  await card.getByLabel('End · UTC-08:00').fill('2027-01-04T08:00');
  await card.getByRole('button', {name:'Add to room calendar'}).click();
  await card.getByLabel('End · UTC-08:00').fill('2027-01-04T09:30');
  await page.setViewportSize({width:390,height:844});
  assert.ok(await card.evaluate(el => el.scrollWidth <= el.clientWidth && el.getBoundingClientRect().right <= innerWidth));
  await card.getByRole('button', {name:'Add to room calendar'}).click();
  await card.getByText('Added to the room calendar by Kim · No invitations sent').waitFor();
  await page.setViewportSize({width:1420,height:980});
  await button(page,'Open room calendar').click();
  await page.getByLabel('Calendar date (UTC)', {exact:true}).fill('2027-01-04');
  const agenda = page.locator('.calendar-agenda');
  await agenda.getByText('Budget review', {exact:true}).waitFor();
  assert.match(await agenda.innerText(), /17:30/);
  await room(page).click();
  await card.getByRole('button', {name:'Undo'}).click();
  await card.getByText('Removed from the room calendar by Kim').waitFor();
}

async function customerService(page) {
  await room(page).click();
  for (const text of ['I wrote down Elena. Please check it.','Done without asking, as Sam allowed · Launch','Took Drill back',
                      'Billed 90.00, ordered 80.00, entries Opening capital'])
    await page.locator('.conversation-log').getByText(text,{exact:true}).waitFor();
  assert.equal(await page.locator('.conversation-log').getByText('Done by Sam · Launch',{exact:true}).count(), 2);
  await reviewEvent(page);
  await perspective(page,'Proposals');
  await page.getByText('No open proposals').waitFor();
  await page.getByText('Recent decisions · 1').waitFor();
  console.log('What was asked, allowed and decided is in the room');

  await search(page,'Elena');
  const results = page.locator('.search-results');
  await results.getByRole('link',{name:'Elena Example',exact:true}).click();
  await page.locator('.tab-title').filter({hasText:'Elena Example'}).waitFor();
  await page.getByText('Prefers calls after 4 pm.').waitFor();
  await page.getByText('elena@example.invalid',{exact:true}).waitFor();
  await page.getByText('Active',{exact:true}).waitFor();
  await page.locator('.wiki-link').getByText('Drill',{exact:true}).click();
  await page.getByText('4.50',{exact:true}).waitFor();
  assert.deepEqual(await loans(page), [['Drill','Elena Example','back'],['Ladder','Elena Example','out']]);
  console.log('The customer, the tool and both loans lead to each other');

  await perspective(page,'Accounting');
  const book = page.locator('.accounting-view');
  await book.getByRole('row',{name:'Net income -80.00'}).waitFor();
  await button(page,'Trial balance').click();
  await book.getByRole('row',{name:'Total 5080.00 5080.00'}).waitFor();
  assert.equal(await book.getByText('Out of balance').count(), 0);
  assert.equal(await book.getByText('Post an entry').count(), 0, 'who may not post is not offered it');
  console.log('The book adds up, with the invoice as corrected');
}

// The work goes on where the tests left it.
async function owner(page, colleague) {
  await memory(page).click();
  await button(page,'Ladder.md').click();
  await button(page,'Take back').click();
  await page.getByText('Took Ladder back',{exact:true}).waitFor();
  assert.deepEqual(await loans(colleague), [['Drill','Elena Example','back'],['Ladder','Elena Example','back']]);
  console.log('The owner takes the ladder back, and the colleague sees it');
}

async function administrator(page, address) {
  await search(page,'Elena');
  await page.getByText('No matches in these sources.').waitFor();
  assert.equal(await page.getByRole('link',{name:/Launch/}).count(), 0);
  await page.goto(address);
  await page.getByRole('heading',{name:'Inbox',exact:true}).waitFor();
  assert.equal(await page.getByText(/Elena|Launch/).count(), 0);
  console.log('The administrator does not see the room, nor by its address');
}

(async () => {
  const browser = await chromium.launch({executablePath:process.env.CHROME_BIN, headless:true});
  try {
    const kim = await signIn(browser,'kim.edn');
    await customerService(kim);
    await room(kim).click();
    const pack = kim.locator('.conversation-log .tried').filter({hasText:'Order 40'});
    await pack.waitFor();
    assert.equal(await pack.getByText('Open the copy').count(),0);
    await pack.getByRole('button',{name:'Save action in a draft'}).click();
    const draft = kim.locator('.review-content');
    await draft.getByText('Simulation behind the first draft').waitFor();
    await draft.getByText('Order 40 drill bits for next week',{exact:true}).first().waitFor();
    await draft.locator('.tried').getByText('Order 40',{exact:true}).waitFor();
    await draft.getByText('Other trials from this Run').click();
    await draft.locator('.tried').getByText('Order 20',{exact:true}).waitFor();
    assert.equal(await draft.getByText('Save action in a draft').count(),0);
    console.log('Kim saves only the selected order and can review its evidence');
    await owner(await signIn(browser,'sam.edn'), kim);
    await administrator(await signIn(browser,'account.edn'), await room(kim).evaluate(a => a.href));
    assert.deepEqual(errors, []);
  } finally {
    await browser.close();
  }
})().catch(e => {console.error(e.message.slice(0,650), e.stack?.match(/work[.]cjs:\d+:\d+/g)); process.exitCode = 1;});
