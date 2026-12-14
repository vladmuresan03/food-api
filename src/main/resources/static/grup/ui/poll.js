import {byId, node, when, request, showError, messageFor} from './common.js';

const mainEl = document.querySelector('main');
const path = '/grup/' + mainEl.dataset.poll;
const defaultAccountName = (mainEl.dataset.accountName || '').trim();
const url = new URL(path, location.origin).href;
let poll, refreshing, busy = false, dirty = false, gone = false;
let choices = new Set(), pass = false;
const cards = new Map();
const own = view => view.votes.find(vote => vote.mine);
const done = view => Boolean(view.winner || view.departed);
const full = view => view.votes.length >= view.expected;
const names = (view,key) => view.votes.filter(v => v.choices.includes(key)).map(v => v.nickname).join(', ');

let pendingChoice = null;
const confirmDialog = byId('confirm-dialog');
if (confirmDialog) {
    confirmDialog.addEventListener('close', () => {
        const action = confirmDialog.returnValue;
        confirmDialog.returnValue = '';
        const chosen = pendingChoice;
        pendingChoice = null;
        if (action === 'confirm' && chosen && !busy && !dirty) {
            submit('alegere', chosen);
        }
    });
}

function askConfirm(title, bodyText, payload) {
    if (!confirmDialog || typeof confirmDialog.showModal !== 'function') {
        if (window.confirm(bodyText)) submit('alegere', payload);
        return;
    }
    pendingChoice = payload;
    byId('confirm-title').textContent = title;
    byId('confirm-body').textContent = bodyText;
    confirmDialog.showModal();
}

function syncDraft() {
    for (const [key,card] of cards) {
        card.querySelector('.pick').setAttribute('aria-pressed',String(choices.has(key)));
    }
    byId('pass').setAttribute('aria-pressed',String(pass));
    byId('save').disabled = busy || !dirty || (!pass && !choices.size) || !byId('nickname').value.trim();
    byId('save').textContent = busy ? 'Se salvează…' : own(poll) ? 'Actualizează votul' : 'Salvează votul';
}

function renderPlace(place,index) {
    const card = node('article',null,'box offer');
    const pick = node('button',null,'pick');
    pick.type = 'button';
    const name = node('span',null,'row');
    name.append(node('strong',(index+1) + '. ' + place.name,'name'),node('small','','tally'));
    pick.append(name,node('b',place.priceLabel || 'Preț necunoscut','price'),
        node('span',place.meal,'meal'),node('span','','mark'),node('small',place.hours || 'Program nepublicat','hours'));
    pick.onclick = () => {
        if (choices.has(place.key)) choices.delete(place.key);
        else choices.add(place.key);
        pass = false;
        onEdit();
    };
    const details = node('details',null,'extra');
    details.append(node('summary', place.hours === 'Meniu permanent' ? 'Preparate, adresă și meniu complet' : 'Detalii și adresă'));
    if (place.details) details.append(node('p',place.details));
    if (place.address) details.append(node('small',place.address));
    const restaurant = node('a','Vezi meniul complet →');
    restaurant.href = '/r/' + encodeURIComponent(place.key);
    details.append(restaurant);
    card.append(pick,details);
    cards.set(place.key,card);
    return card;
}

function renderResults(view) {
    byId('answers').replaceChildren(...view.votes.map(vote => {
        const row = node('li');
        row.append(node('strong',vote.nickname + (vote.mine ? ' (tu)' : '')),
            node('span',view.places.filter(p => vote.choices.includes(p.key)).map(p => p.name).join(' · ') || 'Pas'));
        return row;
    }));
    const remaining = view.expected - view.votes.length;
    const count = view.votes.length + ' din ' + view.expected;
    byId('counter').textContent = count;
    byId('progress').textContent = count + ' răspunsuri';
    byId('decisions').replaceChildren();
    const outcome = byId('outcome');
    const winner = view.places.find(p => p.key === view.winner);
    const final = byId('final');
    final.hidden = !winner;
    if (winner) {
        const unanimous = view.counts[winner.key] === view.expected;
        final.replaceChildren(node('h2',winner.name),node('p',[winner.meal,winner.priceLabel].filter(Boolean).join(' · ')),
            node('strong',winner.address || 'Adresă nepublicată'),node('small',winner.hours || 'Program nepublicat'),
            node('p',names(view,winner.key) + ' · ' + view.counts[winner.key] + ' din ' + view.expected));
        outcome.textContent = unanimous ? 'Toți au acceptat locul ales.' : 'Loc confirmat pentru ' + view.counts[winner.key] + ' din ' + view.expected + '.';
    } else if (view.departed) {
        outcome.textContent = 'Ora plecării a trecut. Votul s-a închis fără o alegere.';
    } else if (!view.votes.length) {
        outcome.textContent = remaining === 1 ? 'Așteptăm primul răspuns.' : 'Așteptăm răspunsurile grupului (' + remaining + ' rămase).';
    } else if (!view.leaders.length) {
        outcome.textContent = remaining > 0
            ? 'Până acum toți au spus pas. Așteptăm încă ' + (remaining === 1 ? 'un răspuns.' : remaining + ' răspunsuri.')
            : 'Toți au spus pas. Puteți modifica voturile sau propune alte localuri.';
    } else {
        const highest = view.counts[view.leaders[0]];
        const tied = view.leaders.length > 1;
        const unanimous = remaining === 0 && highest === view.expected;
        const leading = view.places.filter(p => view.leaders.includes(p.key));
        const waitNote = remaining > 0
            ? (remaining === 1 ? ' (mai așteptăm 1 răspuns)' : ' (mai așteptăm ' + remaining + ' răspunsuri)')
            : '';
        const summary = unanimous ? 'Toți sunt de acord' : (remaining > 0 ? 'Pe primul loc acum · ' : 'Fără unanimitate · ') + highest + ' din ' + view.votes.length;
        outcome.textContent = summary + ' — ' + leading.map(p => p.name).join(' sau ') + '.' + waitNote;
        if (tied) outcome.append(' Egalitate.');
        if (!view.organizer) outcome.append(' Organizatorul poate confirma locul.');
        else if (dirty) outcome.append(' Salvează modificările înainte de confirmare.');
        else for (const place of leading) {
            const label = remaining > 0
                ? 'Confirmă acum ' + place.name + ' · ' + highest + '/' + view.votes.length
                : 'Alege ' + place.name + (unanimous ? '' : ' · ' + highest + ' din ' + view.expected);
            const button = node('button', label, (tied || remaining > 0) ? '' : 'primary');
            button.type = 'button';
            button.onclick = () => {
                if (busy || dirty) return;
                const partial = remaining > 0
                    ? 'Au răspuns ' + view.votes.length + ' din ' + view.expected + ' persoane. '
                    : '';
                const check = partial + 'Confirmi ' + place.name + ' pentru ' + names(view,place.key) + '? Votul se va închide imediat.';
                askConfirm('Confirmă ' + place.name + '?', check, {choice:place.key, revision:view.revision});
            };
            byId('decisions').append(button);
        }
    }
}

function render(view, reset = false) {
    if (poll && view.revision < poll.revision) return;
    if (!poll) byId('places').replaceChildren(...view.places.map(renderPlace));
    poll = view;
    byId('loading').hidden = true;
    byId('poll').hidden = false;
    const mine = own(view);
    const closed = done(view);
    const canVote = !closed && (Boolean(mine) || !full(view));
    const single = view.places.length === 1;
    const whenText = 'Plecare · ' + when(view);
    byId('restart').href = '/grup/nou?date=' + view.date;
    byId('heading').textContent = view.winner ? 'Locul ales' : view.departed ? 'Vot încheiat' : single ? 'Cine vine la prânz?' : 'Unde mergem la prânz?';
    byId('when').textContent = whenText;
    byId('prompt').textContent = canVote ? (single ? 'Vii și tu?' : 'Ce locuri îți convin?') : 'Propunerile grupului';
    byId('directions').hidden = !canVote;
    byId('directions').textContent = single ? 'Bifează localul dacă vii sau apasă Pas.' : 'Bifează toate locurile care îți convin.';
    byId('entry').hidden = !canVote;
    if (!dirty || reset || !canVote) {
        choices = new Set(mine?.choices || []);
        pass = Boolean(mine && !mine.choices.length);
        byId('nickname').value = mine?.nickname || defaultAccountName || '';
        dirty = false;
    }
    byId('notice').textContent = closed ? 'Vot încheiat.' : !canVote ? 'Toate locurile din grup sunt ocupate.' :
        mine && !dirty ? 'Vot salvat. Îl poți modifica din acest browser.' : '';
    for (const [key,card] of cards) {
        card.querySelector('.pick').disabled = !canVote || busy;
        card.querySelector('.tally').textContent = view.counts[key] + ' din ' + view.expected;
    }
    const winner = view.places.find(p => p.key === view.winner);
    const lines = winner ? ['Prânz la ' + winner.name,whenText,winner.address,winner.meal,winner.priceLabel,winner.hours] :
        ['Unde mergem la prânz?',whenText,...view.places.map((p,i) =>
            (i+1) + '. ' + [p.name,p.meal,p.priceLabel].filter(Boolean).join(' · ')),'Votează fără cont'];
    byId('share-title').textContent = winner ? 'Anunță alegerea' : 'Invită grupul';
    byId('share').textContent = navigator.share ? (winner ? 'Distribuie rezultatul' : 'Distribuie invitația') : 'Copiază mesajul pentru WhatsApp';
    byId('message').value = [...lines.filter(Boolean),url].join('\n');
    document.querySelector('.share').hidden = view.departed;
    if (closed) byId('sync').textContent = 'Vot închis';
    syncDraft();
    renderResults(view);
}

function onEdit() {
    dirty = true;
    byId('notice').textContent = 'Modificări nesalvate';
    syncDraft();
    renderResults(poll);
}

byId('nickname').oninput = onEdit;
byId('pass').onclick = () => {
    pass = !pass;
    choices.clear();
    onEdit();
};
byId('ballot').onsubmit = event => {
    event.preventDefault();
    if (byId('save').disabled || done(poll)) return;
    submit('vot',{nickname:byId('nickname').value.trim(),pass,choices:[...choices]});
};

async function submit(action,body) {
    if (busy) return;
    refreshing?.abort();
    busy = true;
    showError('');
    byId('ballot').inert = true;
    byId('decisions').inert = true;
    try {
        const view = await request(path + '/' + action,body);
        render(view,true);
        if (action === 'alegere') window.scrollTo(0,0);
    } catch (error) {
        showError(messageFor(error));
    } finally {
        busy = false;
        byId('ballot').inert = byId('decisions').inert = false;
        render(poll);
        refresh();
    }
}

async function refresh() {
    if (gone || busy || refreshing || document.hidden || (poll && done(poll))) return;
    const controller = new AbortController();
    refreshing = controller;
    try {
        const view = await request(path + '/stare',null,controller.signal);
        if (controller.signal.aborted || busy) return;
        if (!poll || poll.revision !== view.revision || poll.departed !== view.departed) render(view);
        if (!done(view)) byId('sync').textContent = 'Actualizat acum';
        byId('loading').hidden = true;
    } catch (error) {
        if (controller.signal.aborted) return;
        if (error.status === 404 || error.status === 400) {
            gone = true;
            byId('poll').hidden = byId('loading').hidden = true;
            byId('gone').hidden = false;
            showError(messageFor(error));
        } else {
            byId(poll ? 'sync' : 'loading').textContent = 'Reconectare…';
        }
    } finally {
        if (refreshing === controller) refreshing = null;
    }
}

async function copy(message, field) {
    byId('manual').hidden = true;
    try {
        await navigator.clipboard.writeText(message);
        byId('status').textContent = 'Copiat. Poți trimite mesajul în grup.';
    } catch {
        field.hidden = false;
        if (field.parentElement.tagName === 'DETAILS') field.parentElement.open = true;
        field.value = message;
        field.focus();
        field.select();
        byId('status').textContent = 'Folosește comanda Copiază pe textul selectat.';
    }
}
byId('copy').onclick = () => copy(url,byId('manual'));
byId('share').onclick = async () => {
    const message = byId('message').value;
    if (navigator.share) {
        try {
            await navigator.share({title:'FoodFinder · Prânz în grup',text:message.slice(0,-url.length).trim(),url});
            return;
        } catch (error) {
            if (error.name === 'AbortError') return;
        }
    }
    await copy(message,byId('message'));
};

document.addEventListener('visibilitychange',refresh);
setInterval(refresh,7000);
refresh();
