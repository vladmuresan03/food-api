export const byId = id => document.getElementById(id);
export function node(tag, text, cls) {
    const element = document.createElement(tag);
    if (text != null) element.textContent = text;
    if (cls) element.className = cls;
    return element;
}

export function when(plan) {
    const day = new Intl.DateTimeFormat('ro-RO', {weekday:'long', day:'numeric', month:'long'})
        .format(new Date(plan.date + 'T12:00:00'));
    return day + ' · ' + plan.departure.slice(0,5) + (plan.meetingPoint ? ' · ' + plan.meetingPoint : '');
}

export function showError(text) {
    const target = byId('error');
    target.hidden = !text;
    target.textContent = text || '';
    if (text) target.scrollIntoView({block:'nearest'});
}

export async function request(url, body, signal) {
    const options = {credentials:'same-origin', cache:'no-store', signal, headers:{Accept:'application/json, application/problem+json'}};
    if (body) {
        options.method = 'POST';
        options.headers['Content-Type'] = 'application/json';
        options.headers['X-CSRF-TOKEN'] = document.querySelector('meta[name="_csrf"]').content;
        options.body = JSON.stringify(body);
    }
    const response = await fetch(url, options);
    const data = await response.json().catch(() => null);
    if (!response.ok || !data) {
        const fallback = {
            400:'Verifică datele introduse.',
            403:'Sesiunea a expirat sau nu ai permisiunea. Reîncarcă pagina.',
            404:'Acest link a expirat sau nu există.',
            429:'Prea multe încercări. Încearcă din nou peste un minut.'
        };
        const detail = data?.detail;
        const message = response.status < 500 && detail && detail !== 'Validation failed' ? detail : fallback[response.status];
        const error = new Error(message || 'Nu am putut actualiza datele. Încearcă din nou.');
        error.status = response.status;
        throw error;
    }
    return data;
}

export function messageFor(error) {
    return error.status ? error.message : 'Conexiunea a fost întreruptă. Verifică rezultatul și încearcă din nou.';
}
