import {byId, node, when, request, showError, messageFor} from './common.js';

const placesContainer = byId('places');
const cards = [...document.querySelectorAll('.offer')];
const sourceBtns = [...document.querySelectorAll('.source-tab[data-source-mode]')];
const filters = [...document.querySelectorAll('button[data-filter]')];
const searchInput = byId('venue-search');
const clearSearchBtn = byId('clear-search');
const nearBtn = byId('near-btn');
const tray = byId('tray');

// Preserve selection order & chosen optionId (max 3 venues) independently of active search/tab/filter!
const picked = [];
let sourceMode = 'all'; // 'all' | 'daily' | 'permanent'
let sortByDistance = false;
let userCoords = null;
let limitFlash = '';

const norm = s => (s || '').toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '');
const active = filter => filter.getAttribute('aria-pressed') === 'true';
const selectedOption = card => card.querySelector('select').selectedOptions[0];
const pickedIndex = card => picked.findIndex(entry => entry.card === card);
const optionForEntry = entry => [...entry.card.querySelectorAll('option')].find(o => o.value === entry.optionId) || selectedOption(entry.card);

const venueMeta = new Map(cards.map(c => [
    c,
    norm([c.querySelector('.name')?.textContent || '', c.dataset.address || ''].join(' '))
]));
const optionSearchBlob = new Map();
for (const card of cards) {
    for (const o of card.querySelectorAll('option')) {
        optionSearchBlob.set(o, norm([o.dataset.meal, o.dataset.detail, o.dataset.keywords, o.dataset.price].filter(Boolean).join(' ')));
    }
}

function haversineMeters(lat1, lng1, lat2, lng2) {
    const toRad = d => (d * Math.PI) / 180;
    const dLat = toRad(lat2 - lat1);
    const dLng = toRad(lng2 - lng1);
    const a = Math.sin(dLat / 2) ** 2 + Math.cos(toRad(lat1)) * Math.cos(toRad(lat2)) * Math.sin(dLng / 2) ** 2;
    return 2 * 6371000 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
}

function walkMinutes(meters) {
    return Math.max(1, Math.round((meters * 1.28) / 80));
}

function reorderCards(ordered) {
    const move = Object.hasOwn(Element.prototype, 'moveBefore')
        ? el => placesContainer.moveBefore(el, null)
        : el => placesContainer.append(el);
    for (const el of ordered) move(el);
}

// Pre-select venue if coming from /pranz "Propune în grup" link
const params = new URLSearchParams(location.search);
const preferred = cards.find(card => card.dataset.key === params.get('local'));
if (preferred) {
    const select = preferred.querySelector('select');
    const offer = [...select.options].find(o => o.dataset.menu === params.get('meniu'));
    if (offer) select.value = offer.value;
    if (offer || !params.has('meniu')) picked.push({ card: preferred, optionId: select.value });
    placesContainer.prepend(preferred);
}
if (params.has('local') && !picked.length) {
    byId('menu-note').textContent = 'Oferta de pe card nu mai este disponibilă pentru propuneri. Alege altă ofertă.';
}

function renderTray() {
    tray.replaceChildren(...picked.map((entry, idx) => {
        const li = node('li', null, 'tray-chip');
        const offer = optionForEntry(entry).dataset;
        const venueName = entry.card.querySelector('.name').textContent;
        const label = node('span', (idx + 1) + '. ' + venueName + (offer.price ? ' · ' + offer.price : ''));
        const removeBtn = node('button', '×', 'tray-remove');
        removeBtn.type = 'button';
        removeBtn.setAttribute('aria-label', 'Scoate ' + venueName);
        removeBtn.onclick = () => {
            const pos = pickedIndex(entry.card);
            if (pos >= 0) picked.splice(pos, 1);
            limitFlash = '';
            render();
        };
        li.append(label, removeBtn);
        return li;
    }));
    tray.hidden = picked.length === 0;
}

function render() {
    const keys = filters.filter(active).map(filter => filter.dataset.filter);
    const q = norm(searchInput ? searchInput.value.trim() : '');
    if (clearSearchBtn) clearSearchBtn.hidden = !q;

    if (sortByDistance && userCoords) {
        const ordered = [...cards].sort((a, b) => {
            const da = Number(a.dataset.distanceM || Number.POSITIVE_INFINITY);
            const db = Number(b.dataset.distanceM || Number.POSITIVE_INFINITY);
            if (da !== db) return da - db;
            return Number(a.dataset.defaultOrder || 0) - Number(b.dataset.defaultOrder || 0);
        });
        reorderCards(ordered);
    }

    let shown = 0;
    const isFull = picked.length >= 3;
    if (placesContainer) placesContainer.dataset.full = String(isFull);

    for (const card of cards) {
        const select = card.querySelector('select');
        const options = [...select.options];
        const venueMatches = !q || venueMeta.get(card).includes(q);
        const accepted = options.filter(o => {
            if (sourceMode !== 'all' && o.dataset.source !== sourceMode) return false;
            if (!keys.every(key => o.dataset[key] === 'true')) return false;
            if (!q) return true;
            return venueMatches || optionSearchBlob.get(o).includes(q);
        });
        const visible = accepted.length > 0;
        card.hidden = !visible;
        if (!visible) continue;
        shown++;
        options.forEach(o => { o.disabled = o.hidden = !accepted.includes(o); });
        if (!accepted.includes(selectedOption(card))) select.value = accepted[0].value;
        card.querySelector('.alternatives').hidden = accepted.length <= 1;
        const offer = selectedOption(card).dataset;
        const isPicked = pickedIndex(card) >= 0;
        card.querySelector('.pick').setAttribute('aria-pressed', String(isPicked));
        card.querySelector('.price').textContent = offer.price || 'Preț necunoscut';
        card.querySelector('.meal').textContent = offer.meal;
        const hoursEl = card.querySelector('.hours');
        const srcPill = card.querySelector('.source-pill');
        if (srcPill && sourceBtns.length > 0) {
            const isPerm = offer.source === 'permanent';
            srcPill.textContent = isPerm ? 'À la carte' : 'Meniul zilei';
            srcPill.className = 'source-pill ' + (isPerm ? 'source-permanent' : 'source-daily');
            srcPill.hidden = false;
            hoursEl.textContent = isPerm ? '' : (offer.hours || 'Program nepublicat');
            hoursEl.hidden = isPerm;
        } else {
            hoursEl.textContent = offer.hours || 'Program nepublicat';
            hoursEl.hidden = false;
        }
        card.querySelector('.description').textContent = offer.detail || '';
        const tag = card.querySelector('.diet');
        tag.textContent = offer.post === 'true' ? 'De post' : offer.veg === 'true' ? 'Vegetarian' : '';
        tag.hidden = !tag.textContent;
    }

    sourceBtns.forEach(btn => {
        btn.setAttribute('aria-pressed', String(btn.dataset.sourceMode === sourceMode));
    });
    renderTray();
    const count = picked.length;
    byId('none').hidden = shown > 0;
    byId('clear').hidden = !keys.length && !q && sourceMode === 'all';
    byId('empty').textContent = cards.length
        ? 'Nicio ofertă nu corespunde căutării sau filtrelor.'
        : 'Nu avem oferte pentru această zi. Încearcă altă dată.';
    byId('found').textContent = shown === 1 ? '1 local' : shown + ' localuri';
    byId('preview').disabled = count === 0;
    byId('preview').textContent = count === 0
        ? 'Alege cel puțin un loc'
        : count === 3
            ? 'Continuă cu 3 locuri →'
            : 'Continuă cu ' + (count === 1 ? '1 loc' : count + ' locuri') + ' →';
    byId('hint').textContent = limitFlash
        ? limitFlash
        : count === 0
            ? 'Poți alege între 1 și 3 localuri'
            : count === 3
                ? 'Ai ales maximul de 3 locuri — apasă Continuă sau scoate unul cu ×'
                : 'Selecția ta · ' + count + ' din 3 · poți căuta alt local fără să pierzi selecția';
    if (nearBtn) nearBtn.setAttribute('aria-pressed', String(sortByDistance));
}

for (const card of cards) {
    card.querySelector('select').addEventListener('change', () => {
        const pos = pickedIndex(card);
        if (pos >= 0) picked[pos].optionId = selectedOption(card).value;
        limitFlash = '';
        render();
    });
    card.querySelector('.pick').addEventListener('click', () => {
        const pos = pickedIndex(card);
        if (pos >= 0) {
            picked.splice(pos, 1);
            limitFlash = '';
        } else if (picked.length >= 3) {
            limitFlash = 'Ai deja 3 locuri. Scoate unul cu × din bara de jos ca să adaugi altul.';
            render();
            return;
        } else {
            picked.push({ card, optionId: selectedOption(card).value });
            limitFlash = '';
        }
        render();
    });
}

sourceBtns.forEach(btn => btn.addEventListener('click', () => {
    const next = btn.dataset.sourceMode;
    if (!next || next === sourceMode) return;
    sourceMode = next;
    limitFlash = '';
    btn.scrollIntoView({ block: 'nearest', inline: 'nearest', container: 'nearest' });
    render();
}));

if (searchInput) {
    searchInput.addEventListener('input', () => { limitFlash = ''; render(); });
    searchInput.addEventListener('keydown', e => {
        if (e.key === 'Enter' && !e.isComposing) e.preventDefault();
    });
}
if (clearSearchBtn) {
    clearSearchBtn.onclick = () => {
        searchInput.value = '';
        searchInput.focus();
        render();
    };
}

filters.forEach(filter => filter.addEventListener('click', () => {
    filter.setAttribute('aria-pressed', String(!active(filter)));
    limitFlash = '';
    render();
}));

if (nearBtn) {
    nearBtn.addEventListener('click', () => {
        if (sortByDistance) {
            sortByDistance = false;
            const byDefault = [...cards].sort((a, b) => Number(a.dataset.defaultOrder || 0) - Number(b.dataset.defaultOrder || 0));
            reorderCards(byDefault);
            render();
            return;
        }
        if (userCoords) {
            sortByDistance = true;
            render();
            return;
        }
        if (!navigator.geolocation) {
            showError('Browserul nu suportă localizarea geografică.');
            return;
        }
        nearBtn.textContent = 'Localizare…';
        navigator.geolocation.getCurrentPosition(
            pos => {
                userCoords = { lat: pos.coords.latitude, lng: pos.coords.longitude };
                for (const card of cards) {
                    const lat = Number(card.dataset.lat);
                    const lng = Number(card.dataset.lng);
                    if (card.dataset.lat && card.dataset.lng && Number.isFinite(lat) && Number.isFinite(lng)) {
                        const m = haversineMeters(userCoords.lat, userCoords.lng, lat, lng);
                        const mins = walkMinutes(m);
                        card.dataset.distanceM = String(Math.round(m));
                        const pill = card.querySelector('.dist-pill');
                        if (pill) {
                            pill.textContent = mins <= 45 ? '~' + mins + ' min pe jos' : (m / 1000).toFixed(1).replace('.', ',') + ' km';
                            pill.hidden = false;
                        }
                    }
                }
                nearBtn.textContent = 'Aproape ✓';
                sortByDistance = true;
                showError('');
                render();
            },
            () => {
                nearBtn.textContent = 'Aproape de mine';
                showError('Nu am primit acces la locație. Poți folosi căutarea sau filtrele.');
            },
            { enableHighAccuracy: false, timeout: 8000, maximumAge: 300000 }
        );
    });
}

byId('clear').onclick = () => {
    sourceMode = 'all';
    filters.forEach(f => f.setAttribute('aria-pressed', 'false'));
    if (searchInput) searchInput.value = '';
    limitFlash = '';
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
    date: byId('date').value,
    departure: byId('time').value,
    expected: byId('expected').valueAsNumber,
    meetingPoint: byId('meeting').value.trim(),
    options: picked.map(entry => optionForEntry(entry).value)
});

function review(enabled) {
    showError('');
    byId('setup').hidden = enabled;
    byId('review').hidden = !enabled;
    window.scrollTo(0, 0);
    if (!enabled) {
        byId('setup-heading')?.focus({ preventScroll: true });
        return;
    }
    const proposal = plan();
    byId('when').textContent = 'Plecare · ' + when(proposal);
    byId('size-note').textContent = 'Vot pentru până la ' + proposal.expected + ' persoane, inclusiv tu. Poți confirma oricând după primul vot.';
    byId('shortlist').replaceChildren(...picked.map((entry, i) => {
        const item = node('li', null, 'box');
        const offer = optionForEntry(entry).dataset;
        item.append(
            node('strong', (i + 1) + '. ' + entry.card.querySelector('.name').textContent),
            node('p', offer.meal),
            node('small', [offer.price || 'Preț nepublicat', offer.hours].filter(Boolean).join(' · '))
        );
        return item;
    }));
    byId('review-heading')?.focus({ preventScroll: true });
}

function departurePassed() {
    const clock = new Intl.DateTimeFormat('ro-RO', {
        timeZone: 'Europe/Bucharest', year: 'numeric', month: '2-digit', day: '2-digit',
        hourCycle: 'h23', hour: '2-digit', minute: '2-digit'
    });
    const parts = Object.fromEntries(clock.formatToParts(new Date()).map(part => [part.type, part.value]));
    const now = parts.year + '-' + parts.month + '-' + parts.day + ' ' + parts.hour + ':' + parts.minute;
    return byId('date').value + ' ' + byId('time').value <= now;
}

function timeHint() {
    byId('time-note').hidden = !byId('time').value || !departurePassed();
}
byId('time').oninput = timeHint;
timeHint();

function preview() {
    if (!picked.length || !byId('plan').reportValidity()) return;
    if (departurePassed()) {
        showError('Ora plecării a trecut. Alege o altă oră sau o altă zi.');
        byId('time').focus();
        return;
    }
    const closed = picked.find(entry => {
        const end = optionForEntry(entry).dataset.end;
        return end && byId('time').value >= end.slice(0, 5);
    });
    if (closed) {
        showError('La ora aleasă s-a terminat servirea la ' + closed.card.querySelector('.name').textContent + '. Alege o oră mai devreme sau un alt local.');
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
        const {id} = await request('/grup', plan());
        location.assign('/grup/' + id);
    } catch (error) {
        byId('create').disabled = byId('edit').disabled = false;
        showError(messageFor(error));
    }
};
render();
