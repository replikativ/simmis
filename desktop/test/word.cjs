// Exercise the actual sandbox with local assets. No desktop or network needed.
const {chromium} = require('playwright-core');
const JSZip = require('jszip');
const assert = require('node:assert/strict');


async function brief() {
  const zip = new JSZip();
  const w = 'http://schemas.openxmlformats.org/wordprocessingml/2006/main';
  const rel = 'http://schemas.openxmlformats.org/officeDocument/2006/relationships';
  const types = {document:'document.main',header1:'header',footnotes:'footnotes',numbering:'numbering'};
  zip.file('[Content_Types].xml', '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">' +
    '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>' +
    '<Default Extension="png" ContentType="image/png"/>' +
    Object.entries(types).map(([name, type]) => '<Override PartName="/word/'+name+'.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.'+type+'+xml"/>').join('')+'</Types>');
  const rels = entries => '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">'+
    entries.map(([id,type,target])=>'<Relationship Id="'+id+'" Type="'+rel+'/'+type+'" Target="'+target+'"/>').join('')+'</Relationships>';
  zip.file('_rels/.rels', rels([['main','officeDocument','word/document.xml']]));
  zip.file('word/_rels/document.xml.rels',rels([['head','header','header1.xml'],['notes','footnotes','footnotes.xml'],
    ['num','numbering','numbering.xml'],['pic','image','media/logo.png']]));
  const p = text => '<w:p><w:r><w:t>'+text+'</w:t></w:r></w:p>';
  zip.file('word/header1.xml','<w:hdr xmlns:w="'+w+'">'+p('Confidential')+'</w:hdr>');
  zip.file('word/footnotes.xml','<w:footnotes xmlns:w="'+w+'"><w:footnote w:id="1">'+p('Source note')+'</w:footnote></w:footnotes>');
  zip.file('word/numbering.xml','<w:numbering xmlns:w="'+w+'"><w:abstractNum w:abstractNumId="0"><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl></w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num></w:numbering>');
  zip.file('word/media/logo.png', Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=', 'base64'));
  zip.file('word/document.xml',`<w:document xmlns:w="${w}" xmlns:r="${rel}" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>
    ${p('Old plan')}
    <w:p><w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr></w:pPr><w:r><w:t>Scope</w:t></w:r><w:r><w:footnoteReference w:id="1"/></w:r></w:p>
    <w:tbl><w:tblGrid><w:gridCol w:w="3200"/></w:tblGrid><w:tr><w:tc>${p('Clause 7')}</w:tc></w:tr></w:tbl>
    <w:p><w:del w:id="3" w:author="Reviewer"><w:r><w:delText>Removed</w:delText></w:r></w:del><w:ins w:id="4" w:author="Reviewer"><w:r><w:t>Inserted</w:t></w:r></w:ins></w:p>
    <w:p><w:r><w:drawing><wp:inline><wp:extent cx="95250" cy="95250"/><wp:docPr id="1" name="Logo"/><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:blipFill><a:blip r:embed="pic"/></pic:blipFill></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>
    <w:sectPr><w:headerReference w:type="default" r:id="head"/></w:sectPr></w:body></w:document>`);
  return zip.generateAsync({type:'nodebuffer'});
}

async function test() {
  const browser=await chromium.launch({executablePath:process.env.CHROME_BIN});
  try {
    const page=await browser.newPage();
    page.setDefaultTimeout(6000);
    await page.addInitScript(()=>addEventListener('message',e=>{
      if(e.data==='simmis:word-ready') window.ready=true;
    }));
    const errors=[];
    page.on('pageerror',e=>errors.push(e.message));
    page.on('console',m=>{if(m.type()==='error') console.error(m.text().slice(0,250));});
    const assets={'/word-editor.html':'word-editor.html','/word-editor.js':'target/word-editor.js',
      '/word-editor.css':'node_modules/@docx-editor.dev/core/dist/editor.css'};
    await page.route('**/*',route=>{
      const key=new URL(route.request().url()).pathname;
      if (key==='/') return route.fulfill({contentType:'text/html',body:'<iframe width="960" height="640" sandbox="allow-scripts" src="/word-editor.html"></iframe>'});
      if (!assets[key]) {errors.push(key);return route.abort();}
      return route.fulfill({path:assets[key]});
    });
    const open=async bytes=>{
      await page.goto('http://simmis.test/');
      await page.waitForFunction(()=>window.ready);
      await page.evaluate(raw=>{
        const channel=new MessageChannel();
        window.port=channel.port1;
        port.onmessage=e=>{if(typeof e.data==='string')window.statusText=e.data;else window.result=Array.from(new Uint8Array(e.data));};
        document.querySelector('iframe').contentWindow.postMessage(new Uint8Array(raw).buffer,'*',[channel.port2]);
      },Array.from(bytes));
      await page.waitForFunction(()=>window.statusText==='ready');
      return page.frameLocator('iframe');
    };
    const original=await brief();
    const frame=await open(original);
    await frame.getByText('Old plan',{exact:true}).first().click();
    await page.keyboard.press('End');
    await page.keyboard.type(' updated');
    await page.evaluate(()=>port.postMessage('serialize'));
    await page.waitForFunction(()=>window.result);
    const saved=Buffer.from(await page.evaluate(()=>window.result));

    const before=await JSZip.loadAsync(original), after=await JSZip.loadAsync(saved);
    const parts = zip => Object.keys(zip.files).filter(k=>!zip.files[k].dir).sort();
    assert.deepEqual(parts(after),parts(before));
    // Compare the entire XML tree, ignoring namespace declarations, attribute
    // ordering, indentation and generated Word paragraph identifiers.
    const canonical = xml => page.evaluate(text=>{
      const parse = node => [node.namespaceURI,node.localName,
        Array.from(node.attributes).filter(a=>a.prefix!=='xmlns' && a.name!=='xmlns' &&
          !['w14:paraId','w14:textId'].includes(a.name))
          .map(a=>[a.namespaceURI,a.localName,a.value]).sort(),
        node.children.length ? Array.from(node.children,parse) : node.textContent];
      const doc=new DOMParser().parseFromString(text,'application/xml');
      if (doc.querySelector('parsererror')) throw Error('Invalid XML');
      return parse(doc.documentElement);
    },xml);
    for (const part of parts(before)) {
      if (part.endsWith('.png')) {
        assert.deepEqual(await after.file(part).async('nodebuffer'),await before.file(part).async('nodebuffer'));
      } else {
        const expected=(await before.file(part).async('string')).replace('Old plan','Old plan updated');
        assert.deepEqual(await canonical(await after.file(part).async('string')),await canonical(expected),part);
      }
    }
    await (await open(saved)).getByText('Old plan updated').first().waitFor();
    const reopened=page.frameLocator('iframe');
    await reopened.getByText('Old plan updated').first().click();
    await page.keyboard.press('End');
    await page.keyboard.press('Shift+Home');
    const bold=reopened.getByRole('button',{name:'Bold'});
    await bold.click();
    await reopened.locator('[aria-label=Bold][aria-pressed=true]').waitFor();
    await reopened.getByRole('button',{name:'Undo'}).click();
    await reopened.locator('[aria-label=Bold][aria-pressed=false]').waitFor();
    await reopened.getByRole('button',{name:'Redo'}).click();
    await reopened.locator('[aria-label=Bold][aria-pressed=true]').waitFor();
    await reopened.getByRole('button',{name:'Align center'}).click();
    await reopened.locator('[aria-label="Align center"][aria-pressed=true]').waitFor();
    await reopened.getByRole('button',{name:'Increase font size'}).click();
    assert.deepEqual(errors,[]);
    console.log('DOCX edit, package preservation and reopen passed');
  } finally { await browser.close(); }
}
test().catch(e=>{console.error(e.message.slice(0,500));process.exitCode=1;});
