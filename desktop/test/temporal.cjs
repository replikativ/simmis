// Read-only navigation against the auto-login reviewer demo.
const {chromium} = require('playwright-core');
const assert = require('node:assert/strict');
const origin = 'http://127.0.0.1:' + (process.env.SIMMIS_DESKTOP_PORT || '47295');
(async () => {
  const browser = await chromium.launch({executablePath: process.env.CHROME_BIN});
  try {
    const page = await browser.newPage({viewport: {width: 1400, height: 900}});
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    page.setDefaultTimeout(12000);
    const open = async workspace => {
      await page.goto(origin + '/?workspace=' + workspace);
      await page.getByText('Online', {exact:true}).waitFor();
    };
    const button = name => page.getByRole('button', {name, exact:true});
    await open('inbox');
    await page.getByText('Review proposals', {exact:true}).first().waitFor();
    for (const id of ['research', 'campaigns', 'intake'])
      assert.equal(await page.locator('a[href*="workspace=' + id + '"]').count(), 0);
    await open('feed');
    await page.getByText('Across rooms', {exact:true}).waitFor();
    await page.locator('.activity-view .briefing-row').first().or(page.getByText('No recent posts.')).waitFor();
    let shopOption = 'shop/studio';
    if (process.env.SIMMIS_SHOP_STUDY?.endsWith('reported-study.edn')) {
      await open('simulations');
      shopOption = await page.locator('option[value^="shop/"]').getAttribute('value');
      assert.match(shopOption, /^shop\/[a-f0-9-]{36}$/);
      const room = 'room.' + shopOption.slice(5);
      await open(room);
      const card = page.locator('.simulation-card');
      await card.getByText('View Run', {exact:true}).click();
      await card.getByText(/· selected/).waitFor();
      await card.getByText('View source · Experiments/Shop/ship.clj', {exact:true}).click();
      const code = card.locator('details[open] pre code[data-language="clojure"]').filter({hasText:'shop.model'});
      await code.waitFor();
      const source = await code.textContent();
      assert.match(source, /\(ns shop\.model\)\s+\(defn main/);
      assert.equal(await code.evaluate(node => {
        const selection = window.getSelection();
        selection.selectAllChildren(node);
        const text = selection.toString();
        selection.removeAllRanges();
        return text;
      }), source);
      for (const colorScheme of ['light','dark']) {
        await page.emulateMedia({colorScheme});
        const colors = await code.evaluate(node => ['.tok-keyword', '.tok-variableName']
          .map(selector => getComputedStyle(node.querySelector(selector)).color));
        assert.notEqual(colors[0], colors[1]);
      }
      await page.emulateMedia({colorScheme:'light'});
      assert.equal(await card.count(), 1);
      await card.getByText(/^View report · Notes/).click();
      assert.equal((await card.locator('details[open] pre code').filter({hasText:'shop.model'}).last().textContent()).trim(), source.trim());
      await button('Review changes').click();
      await page.getByText('2 changed files').waitFor();
      assert.equal(await page.locator('.review-file').count(), 2);
      await open(room);
      if (process.env.SIMMIS_SHOP_FORECAST) {
        await button('Explore forecast').click();
        await page.getByText('Can packing keep up with demand?').waitFor();
        assert.equal(await page.locator(".simulation-study .profit-range").count(), 4);
        await page.getByLabel('Forecast seed').selectOption('1');
        await page.getByText('How did the forecast perform?').click();
        await page.getByText(/Mean CRPS in orders/).waitFor();
        await page.getByText('Source and Runs', {exact:true}).click();
        await page.locator('pre code').filter({hasText:'(defn forecast'}).waitFor();
        await button('Review forecast code').click();
        await page.getByText('Experiments/Shop/demand.clj', {exact:true}).filter({visible:true}).first().waitFor();
        assert.deepEqual(await page.locator('.review-file h2').allTextContents(),
          ['Experiments/Shop/demand.clj', 'Experiments/Shop/dispatch.clj']);
        await open(room);
      }
      if (process.env.SIMMIS_SHOP_DESIGN) {
        await button('Compare staffing').click();
        await page.getByText('Which staffing rule holds up?').waitFor();
        const row = page.locator('.simulation-study tr').filter({hasText:'Candidate'});
        await row.getByText('38 / 128', {exact:true}).waitFor();
        await page.getByLabel('Demand model', {exact:true}).selectOption('1');
        await row.getByText('0 / 128', {exact:true}).waitFor();
        await page.getByText('Read the agent’s decision memo').click();
        await page.getByText('Source and Runs', {exact:true}).click();
        await page.locator('pre code').filter({hasText:'(defn decide'}).waitFor();
        await button('Review strategy and memo').click();
        await page.locator('.review-file h2').first().waitFor();
        assert.deepEqual(await page.locator('.review-file h2').allTextContents(),
          ['Experiments/Shop/strategy.clj', 'Notes/Staffing-decision.md']);
        console.log('Strategy review', page.url());
        await open(room);
      }
      if (process.env.SIMMIS_SHOP_INDEPENDENT) {
        await button('Explore simulation').click();
        await button('Agent experiment').click();
        const study = page.locator('.simulation-study');
        await study.getByText('128 / 128', {exact:true}).waitFor();
        await study.getByText('5 / 128', {exact:true}).waitFor();
        await study.getByText('Compare with fixed shifts').click();
        await study.getByText('Source and Runs', {exact:true}).click();
        await study.getByText('Failed', {exact:true}).waitFor();
        await study.getByText('Passed', {exact:true}).waitFor();
        await study.locator('pre code').filter({hasText:'(defn simulate-path'}).waitFor();
        await button('Review experiment and results').click();
        await page.locator('.review-file h2').first().waitFor();
        assert.deepEqual(await page.locator('.review-file h2').allTextContents(),
          ['Experiments/Shop/independent.clj', 'Notes/Independent-test.md']);
        console.log('Independent review', page.url());
        await open(room);
      }
      if (process.env.SIMMIS_SHOP_WORKFLOW) {
        await button('Explore simulation').click();
        await button('Forecast workflow').click();
        const study = page.locator('.simulation-study');
        await study.getByText(/selected trial 5 of 6/).waitFor();
        await study.getByText(/from 99.8 to 24.0 orders/).waitFor();
        if (process.env.SIMMIS_SHOP_REGRESSION) {
          await page.getByText('Regression detected · Keep the earlier workflow', {exact:true}).click();
          const row = label => page.locator('tr').filter({hasText: label});
          assert.deepEqual(await row('Rising orders · Forecast error').locator('td').allTextContents(),
            ['Rising orders · Forecast error', '22.2', '71.4', 'Worse']);
          assert.deepEqual(await row('Quiet weeks · Forecast error').locator('td').allTextContents(),
            ['Quiet weeks · Forecast error', '136.9', '48.3', 'Better']);
          await page.getByText('Replay runs', {exact:true}).click();
          await row('Quiet weeks · 193').waitFor();
        }
        if (process.env.SIMMIS_SHOP_REPAIR) {
          await page.getByLabel('Workflow version', {exact:true}).selectOption('1');
          await study.getByText(/selected trial 5 of 5/).waitFor();
          await study.getByText(/from 24.0 to 71.0 orders/).waitFor();
          await study.getByText(/Development history .*failed version/).click();
          await study.getByText(/Version 1 .*simulation trials/).click();
          await study.getByText(/Unmatched delimiter/).first().waitFor();
        }
        await study.getByText('How did the planner choose?').click();
        await study.locator('details').filter({hasText:'How did the planner choose?'}).locator('pre code').filter({hasText:'(defn step'}).waitFor();
        await study.getByText('Selected', {exact:true}).waitFor();
        await button('Review workflow and results').click();
        await page.locator('.review-file h2').first().waitFor();
        assert.deepEqual(await page.locator('.review-file h2').allTextContents(),
          process.env.SIMMIS_SHOP_REPAIR
            ? ['Experiments/Shop/Repair/planner.clj', 'Experiments/Shop/Repair/selected.clj', 'Notes/Repair-test.md']
            : ['Experiments/Shop/planner.clj', 'Experiments/Shop/selected.clj', 'Notes/Workflow-test.md']);
        console.log('Workflow review', page.url());
        await open(room);
      }
      if (process.env.SIMMIS_SHOP_WIKI_TRIAL) {
        await button('Compare wiki tasks').click();
        await page.getByText('Wiki task revision', {exact:true}).waitFor();
        await page.getByText(/Across 8 (pairs unseen by the editor|previously tested pairs)/).waitFor();
        await page.getByText('What counts as a pass?', {exact:true}).click();
        await page.getByText(/omit the old one/).waitFor();
        await page.getByText('Compare instructions', {exact:true}).click();
        const tasks = page.locator('details[open]').filter({hasText:'Compare instructions'}).locator('p');
        assert.equal(await tasks.count(), 2);
        const [before, after] = await tasks.allTextContents();
        assert.notEqual(before, after);
        for (const phase of ['Development', 'Validation', 'Held-out']) {
          await button(phase).click();
          const detail = page.locator('.workflow-comparison');
          await detail.getByText('Evaluation · Wiki maintenance · ' + phase.toLowerCase(), {exact:true}).waitFor();
          await detail.getByText(/Original .* passed · Revised/).waitFor();
          assert.equal(await detail.locator('.property-table tbody tr').count(), 4);
          if (process.env.SIMMIS_WIKI_REGRADE) {
            const rubric = detail.locator('.wiki-regrade');
            const original = await rubric.locator('summary').innerText() === 'Results by criterion';
            await rubric.locator('summary').click();
            await rubric.getByText('Preservation', {exact:true}).waitFor();
            assert.equal(await rubric.locator('tbody tr').count(), 4);
            await detail.locator('.property-table summary').first().click();
            if (original) assert.equal(await detail.getByText(/^Regrade /).count(), 0);
            else await detail.getByText(/^Regrade (missed|passed)/).first().waitFor();
          }
        }
        await page.getByText('Evidence and revisions', {exact:true}).click();
        await page.getByText(/Validation scorecard/).first().waitFor();
        await button('Review proposed task').click();
        await page.locator('.review-file h2').filter({hasText:'Experiments/Wiki/task.md'}).waitFor();
        console.log('Wiki task review', page.url());
        if (process.env.SIMMIS_WIKI_FEEDBACK) {
          await page.getByRole('button', {name:/^Evaluation · [0-9]+ of 12 passed/}).waitFor();
          await button('Previous revision').waitFor();
          await button('Request changes').waitFor();
          await button('Open room thread').click();
          await page.locator('section.column').nth(1).locator('.thread-root').waitFor();
          await button('Open proposal').click();
          await page.locator('.review-comments').getByText(/Reviewer · Recorded rehearsal/).waitFor();
          await button('Previous revision').click();
          await button('Latest revision').waitFor();
          assert.equal(await button('Request changes').count(), 0);
          await button('Latest revision').click();
          await button('Close Thread · Juniper House').click();
          await button('Request changes').waitFor();
        }
        await open(room);
      }
      await button('Explore simulation').click();
      await page.getByText('Juniper House · Monday planning', {exact:true}).waitFor();
      assert.equal(await page.getByLabel('Experiment', {exact:true}).inputValue(), shopOption);
      await page.getByText('Inspect proposed simulator', {exact:true}).click();
      assert.equal(await page.locator('pre code[data-language="clojure"]').filter({hasText:'shop.model'}).textContent(), source);
    }
    await open('room.studio');
    await button('Browse by date').click();
    await page.getByText('Recorded messages', {exact:true}).waitFor();
    const day = page.getByLabel('Calendar date (UTC)', {exact:true});
    const today = await day.inputValue();
    await button('Choose Calendar date (UTC)').click();
    await button('Previous month').click();
    await page.locator('.date-days button').first().click();
    await page.waitForFunction(d => document.querySelector('input[type=date]')?.value < d, today);
    await button('Today').click();
    await page.waitForFunction(d => document.querySelector('input[type=date]')?.value === d, today);
    await button('Previous period').click();
    await page.waitForFunction(d => document.querySelector('input[type=date]')?.value < d, today);
    await button('Today').click();
    await page.waitForFunction(d => document.querySelector('input[type=date]')?.value === d, today);
    for (const level of ['month','year','day']) {
      await page.getByLabel('Period', {exact:true}).selectOption(level);
      await page.waitForFunction(l => document.querySelector('select[aria-label=Period]')?.value === l, level);
    }
    await page.getByLabel('Timeline source').selectOption('runs');
    await button('Wiki batches').click();
    await button('All runs').waitFor();
    await button('Graph').click();
    await page.locator('.ancestry').waitFor();
    await button('Timeline').click();
    await page.getByText('Recorded messages', {exact:true}).waitFor();
    await open('simulations');
    const experiment = page.getByLabel('Experiment', {exact:true});
    await experiment.waitFor();
    if (process.env.SIMMIS_STUDIO_COMPARISON) {
      await experiment.selectOption('evaluations/studio');
      await page.getByText(/Recorded attempts/).waitFor();
      await page.locator('.workflow-comparison tbody summary').first().click();
      await page.locator('.workflow-comparison tbody code').first().waitFor();
      const comparisons = page.getByLabel('Benchmark comparison', {exact:true});
      if (await comparisons.count()) {
        const choices = await comparisons.locator('option').allTextContents();
        assert.ok(choices.length > 1);
        await comparisons.selectOption({index:1});
        await page.getByText('Evaluation · ' + choices[1], {exact:true}).waitFor();
        await comparisons.selectOption({index:0});
        await page.getByText('Evaluation · ' + choices[0], {exact:true}).waitFor();
      }
    }
    if (process.env.SIMMIS_SHOP_STUDY) {
      await experiment.selectOption(shopOption);
      const waiting = n => page.getByText(new RegExp('^' + n + ' orders waiting after 4 weeks')).waitFor();
      await waiting(1381);
      await page.getByLabel('Extra shifts', {exact:true}).selectOption('2');
      await waiting(541);
      await page.getByLabel('Newsletter', {exact:true}).selectOption('1');
      await waiting(941);
      await page.getByLabel('Weekly orders', {exact:true}).selectOption('500');
      await waiting(141);
      await page.getByLabel('Newsletter', {exact:true}).selectOption('0');
      await waiting(0);
      await page.getByText('What if demand fell instead?', {exact:true}).click();
      await page.getByText('315', {exact:true}).first().waitFor();
      await page.getByText('Inspect proposed simulator', {exact:true}).click();
      await page.locator('pre code').filter({hasText:'shop.model'}).waitFor();
    }
    await experiment.selectOption('experiments/team');
    await button('Scenarios').click();
    await page.getByText(/Warehouse demand/).waitFor();
    await button('Results').click();
    await page.getByText('Warehouse scenarios').waitFor();
    assert.deepEqual(errors, []);
    console.log('Inbox, Feed, Calendar, Graph, wiki batches and Simulations passed');
  } finally { await browser.close(); }
})();
