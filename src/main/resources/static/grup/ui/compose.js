import {byId, node, when, request, showError, messageFor} from './common.js';

const cards = [...document.querySelectorAll('.offer')];
const filters = [...document.querySelectorAll('button[data-filter]')];
const picked = new Set();
const params = new URLSearchParams(location.search);
const preferred = cards.find(card => card.dataset.key === params.get('local'));
if (preferred) {
    const select = preferred.querySelector('select');
    const offer = [...select.options].find(o => o.dataset.menu === params.get('meniu'));
    if (offer) select.value = offer.value;
    if (offer || !params.has('meniu')) picked.add(preferred);
    byId('places').prepend(preferred);
}
if (params.has('local') && !picked.size) {
    byId('menu-note').textContent = 'Oferta de pe card nu mai este disponibilă pentru propuneri. Alege altă ofertă.';
}

const active = filter => filter.getAttribute('aria-pressed') === 'true';
const selected = card => card.querySelector('select').selectedOptions[0];
const visiblePicks = () => [...picked].filter(card => !card.hidden);

function render() {
    const keys = filters.filter(active).map(filter => filter.dataset.filter);
    let shown = 0;
    for (const card of cards) {
        const select = card.querySelector('select');
        const options = [...select.options];
        const accepted = options.filter(o => keys.every(key => o.dataset[key] === 'true'));
        card.hidden = !accepted.length;
        if (card.hidden) continue;
        shown++;
        options.forEach(o => { o.disabled = o.hidden = !accepted.includes(o); });
        if (!accepted.includes(selected(card))) select.value = accepted[0].value;
        card.querySelector('.alternatives').hidden = accepted.length <= 1;
        const offer = selected(card).dataset;
        card.querySelector('.pick').setAttribute('aria-pressed', String(picked.has(card)));
        card.querySelector('.price').textContent = offer.price || 'Preț necunoscut';
        card.querySelector('.meal').textContent = offer.meal;
        card.querySelector('.hours').textContent = offer.hours || 'Program nepublicat';
        card.querySelector('.description').textContent = offer.detail || '';
        const tag = card.querySelector('.diet');
        tag.textContent = offer.post === 'true' ? 'De post' : offer.veg === 'true' ? 'Vegetarian' : '';
        tag.hidden = !tag.textContent;
    }
    const count = visiblePicks().length;
    byId('none').hidden = shown > 0;
    byId('clear').hidden = !keys.length;
    byId('empty').textContent = cards.length ? 'Nicio ofertă nu corespunde filtrelor.' : 'Nu avem oferte pentru această zi. Încearcă altă dată.';
    byId('found').textContent = shown === 1 ? '1 local' : shown + ' localuri';
    byId('preview').disabled = count === 0;
    byId('preview').textContent = count ? 'Propune ' + (count === 1 ? 'un loc' : count + ' locuri') + ' →' : 'Alege cel puțin un loc';
    byId('hint').textContent = picked.size > count ? 'Locurile ascunse de filtre nu vor fi incluse.' : 'Selecția ta · ' + count + ' din 3';
}

for (const card of cards) {
    card.querySelector('select').addEventListener('change', render);
    card.querySelector('.pick').addEventListener('click', () => {
        if (picked.has(card)) picked.delete(card);
        else if (visiblePicks().length === 3) {
            byId('hint').textContent = 'Ai deja 3 locuri. Scoate unul ca să poți adăuga altul.';
            return;
        } else {
            // A hidden selection must never silently become a fourth proposal.
            if (picked.size === 3) picked.delete([...picked].find(item => item.hidden));
            picked.add(card);
        }
        render();
    });
}
filters.forEach(filter => filter.addEventListener('click', () => {
    filter.setAttribute('aria-pressed', String(!active(filter)));
    render();
}));
byId('clear').onclick = () => {
    filters.forEach(f => f.setAttribute('aria-pressed','false'));
    render();
};
byId('date').onchange = () => {
    const date = byId('date');
    if (!date.reportValidity()) return;
    params.set('date', date.value);
    params.delete('meniu');
    location.assign('/grup/nou?' + params);
};

const plan = () => ({
    date:byId('date').value,
    departure:byId('time').value,
    expected:byId('expected').valueAsNumber,
    meetingPoint:byId('meeting').value.trim(),
    options:visiblePicks().map(card => selected(card).value)
});
function review(enabled) {
    showError('');
    byId('setup').hidden = enabled;
    byId('review').hidden = !enabled;
    window.scrollTo(0,0);
    if (!enabled) return;
    const proposal = plan();
    byId('when').textContent = 'Plecare · ' + when(proposal);
    byId('size-note').textContent = 'Vot pentru până la ' + proposal.expected + ' persoane, inclusiv tu. Poți confirma oricând după primul vot.';
    byId('shortlist').replaceChildren(...visiblePicks().map((card,i) => {
        const item = node('li',null,'box');
        const offer = selected(card).dataset;
        item.append(node('strong',(i+1) + '. ' + card.querySelector('.name').textContent),
            node('p',offer.meal), node('small',[offer.price || 'Preț nepublicat',offer.hours].filter(Boolean).join(' · ')));
        return item;
    }));
}

function departurePassed() {
    const clock = new Intl.DateTimeFormat('ro-RO', {
        timeZone:'Europe/Bucharest',year:'numeric',month:'2-digit',day:'2-digit',
        hourCycle:'h23',hour:'2-digit',minute:'2-digit'
    });
    const parts = Object.fromEntries(clock.formatToParts(new Date()).map(part => [part.type,part.value]));
    const now = parts.year + '-' + parts.month + '-' + parts.day + ' ' + parts.hour + ':' + parts.minute;
    return byId('date').value + ' ' + byId('time').value <= now;
}

function timeHint() {
    byId('time-note').hidden = !byId('time').value || !departurePassed();
}
byId('time').oninput = timeHint;
timeHint();

function preview() {
    if (!visiblePicks().length || !byId('plan').reportValidity()) return;
    if (departurePassed()) {
        showError('Ora plecării a trecut. Alege o altă oră sau o altă zi.');
        return;
    }
    const closed = visiblePicks().find(card => {
        const end = selected(card).dataset.end;
        return end && byId('time').value >= end.slice(0,5);
    });
    if (closed) {
        showError('La ora aleasă s-a terminat servirea la ' + closed.querySelector('.name').textContent + '. Alege o oră mai devreme sau un alt local.');
        return;
    }
    review(true);
}
byId('preview').onclick = preview;
byId('edit').onclick = () => review(false);
byId('plan').onsubmit = async event => {
    event.preventDefault();
    if (byId('review').hidden) return preview();
    if (byId('create').disabled) return;
    if (departurePassed()) {
        review(false);
        timeHint();
        byId('time').focus();
        return;
    }
    byId('create').disabled = byId('edit').disabled = true;
    showError('');
    try {
        const {id} = await request('/grup',plan());
        location.assign('/grup/' + id);
    } catch (error) {
        byId('create').disabled = byId('edit').disabled = false;
        showError(messageFor(error));
    }
};
render();
