package io.github.robhannan.playtracker.core.report

/** Local controls for the achievement page. Without JavaScript the complete server-ordered list stays visible. */
internal object AchFilter {
    const val CONTROLS = """
<div id="achfilters" hidden>
  <input type="search" id="aq" aria-label="Search achievements" placeholder="Search names and descriptions" autocomplete="off">
  <label>Status<select id="astatus"><option value="">All</option><option value="1">Unlocked</option><option value="0">Locked</option></select></label>
  <label>Sort by<select id="asort">
    <option value="new">Newest first</option><option value="old">Oldest first</option>
    <option value="az">Name A–Z</option><option value="za">Name Z–A</option>
    <option value="rare">Rarest first</option><option value="common">Most common first</option>
  </select></label>
  <label hidden>Platform<select id="aplatform"><option value="">All platforms</option></select></label>
  <div class="achresults"><span class="small muted" role="status" id="acount"></span><button class="quiet" type="button" id="areset">Reset</button></div>
</div>"""

    const val CSS = """
#achfilters{display:grid;grid-template-columns:minmax(0,2fr) minmax(0,3fr);gap:8px 10px}
#achfilters label{font-size:.85rem;color:var(--muted)}
#achfilters select{display:block;width:100%;margin-top:4px;font-size:.95rem;padding:8px}
#aq,#achfilters label:last-of-type,.achresults{grid-column:1/-1}
.achresults{display:flex;align-items:center;justify-content:space-between;gap:8px}
#areset{font-size:.85rem;padding:5px 12px}
"""

    const val JS = """
(function(){
  const byId = id => document.getElementById(id);
  const q = byId('aq'), status = byId('astatus'), sort = byId('asort'), platform = byId('aplatform');
  const groups = Array.from(document.querySelectorAll('.achlist'), list => ({
    list, section: list.closest('section'),
    rows: Array.from(list.children, el => {
      const name = el.querySelector('strong').textContent;
      const desc = el.querySelector('.adesc');
      return {el, name, text: (name + ' ' + (desc ? desc.textContent : '')).toLowerCase(),
              earned: el.dataset.earned, time: Number(el.dataset.time), rarity: Number(el.dataset.rarity)};
    })
  }));
  const total = groups.reduce((n, g) => n + g.rows.length, 0);
  if (!total) return;
  const platforms = new Set(groups.map(g => g.section.dataset.platform));
  if (platforms.size > 1) {
    platforms.forEach(p => platform.add(new Option(p, p)));
    platform.parentElement.hidden = false;
  }
  if (!groups.some(g => g.rows.some(r => Number.isFinite(r.rarity)))) {
    sort.querySelectorAll('[value=rare],[value=common]').forEach(o => o.remove());
  }
  const names = new Intl.Collator('en-GB', {numeric:true, sensitivity:'base'});
  function compare(a,b) {
    const mode = sort.value;
    if (mode === 'az' || mode === 'za') return names.compare(a.name,b.name) * (mode === 'az' ? 1 : -1);
    const byDate = mode === 'new' || mode === 'old';
    const field = byDate ? 'time' : 'rarity';
    const x = a[field], y = b[field];
    if (Number.isFinite(x) && Number.isFinite(y)) return (mode === 'new' || mode === 'common') ? y-x : x-y;
    if (Number.isFinite(x)) return -1;
    if (Number.isFinite(y)) return 1;
    return byDate ? b.earned - a.earned : 0;
  }
  function reorder() {
    groups.forEach(g => g.rows.slice().sort(compare).forEach(r => g.list.appendChild(r.el)));
  }
  function filter() {
    const term = q.value.trim().toLowerCase();
    let count = 0;
    for (const g of groups) {
      const selected = !platform.value || platform.value === g.section.dataset.platform;
      let matches = 0;
      for (const r of g.rows) {
        r.el.hidden = (status.value !== '' && r.earned !== status.value) || !r.text.includes(term);
        if (!r.el.hidden) matches++;
      }
      // Keep the source's missing-details note when it explains an empty locked list.
      const note = g.section.querySelector('.amissing');
      if (note) note.hidden = !!term || (status.value === '1' && note.hasAttribute('data-locked'));
      g.section.hidden = !selected || (!matches && (!note || note.hidden));
      if (selected) count += matches;
    }
    byId('acount').textContent = count ? count + ' of ' + total + ' listed' : 'No listed achievements match.';
  }
  q.addEventListener('input', filter);
  status.addEventListener('change', filter);
  platform.addEventListener('change', filter);
  sort.addEventListener('change', reorder);
  byId('areset').addEventListener('click', () => {
    q.value = status.value = platform.value = '';
    sort.value = 'new';
    reorder();
    filter();
  });
  if (sort.value !== 'new') reorder();
  filter();
  byId('achfilters').hidden = false;
})();
"""
}
