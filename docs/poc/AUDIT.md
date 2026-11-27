# Audit catalog POC — 14 septembrie 2026

Sursă: API-ul public, captură 2026-09-14T13:18:09.172544+00:00. Audit read-only; fără modificări în producție.

## Constatări

- 7 locații, 1.347 oferte publice distincte; acoperire completă a locațiilor returnate de API.
- Toate locațiile au o adresă în catalog, dar 0/7 au coordonate și 0/7 au cartier asociat. Adresele nu au fost validate cu surse externe.
- 1.347/1.347 oferte au image_url=null și includes=null în API v1. Aceasta este lipsă în proiecția publică, nu dovada absenței imaginilor/ingredientelor în sistemul vechi.
- 960/1.347 oferte au portion_g=null; 5 oferte nu au preț.
- Freshness este unknown pentru toate cele 7 meniuri agregate; importul nu dovedește actualitatea prețurilor.
- Anomalie concretă: Coca Cola 2L. are portion_g=2 în ambele locații Big Belly. Unitățile din import necesită verificare; nu convertim volume în grame.

## Relevanța recomandărilor

Cererile publice la 25, 40 și 50 lei au returnat câte trei rezultate în buget; cererile următoare nu au repetat ID-urile excluse. Detaliul primei oferte din fiecare set a răspuns. Acesta este un test HTTP al contractului, nu un test end-to-end al interfeței Android/iOS.

| Buget | Primele propuneri |
|---|---|
| 25.00 lei | LEGUME PROASPETE — 12.00 lei; Home Pasta - Spaghetti — 23.75 lei; Omletă cu cașcaval — 22.00 lei |
| 40.00 lei | PACHEȚELE DE PRIMĂVARĂ VEGETARIENE / PUI — 35.00 lei; Pasta Kit 1 — 32.00 lei; Omletă cu cașcaval — 22.00 lei |
| 50.00 lei | PACHEȚELE DE PRIMĂVARĂ VEGETARIENE / PUI — 35.00 lei; Pasta Kit 1 — 32.00 lei; Omletă cu cașcaval — 22.00 lei |

Pasta Kit și Home Pasta necesită clasificare privind prepararea/consumul; Legume proaspete necesită verificare ca garnitură vs masă. Numele singur nu autorizează clasificarea finală.

## Acoperire pe locație

| Locație | Oferte | Fără preț | Fără gramaj | Candidați provizorii |
|---|---:|---:|---:|---:|
| Big Belly Fabricii | 181 | 0 | 140 | 12 |
| Big Belly Mănăștur | 181 | 0 | 140 | 12 |
| Jaxx Gastropub | 235 | 5 | 174 | 0 |
| My Thai | 206 | 0 | 125 | 12 |
| Nobori | 122 | 0 | 122 | 12 |
| Roata Făget | 314 | 0 | 216 | 12 |
| Tortelli Pasta Bar | 108 | 0 | 43 | 12 |

## Selecție provizorie

72 de oferte candidate, maximum 12/locație, în intervalul 15–70 lei, distribuite între secțiuni și fără repetarea dish_id în aceeași locație. Aceste praguri sunt o propunere de audit, nu reguli aprobate ale produsului. Nu au fost activate filtre noi în producție.

Clasificarea automată folosește numai denumirea secțiunii: 399 oferte în secțiuni evident auxiliare, 414 în secțiuni candidate pentru mâncare, 534 neclasificate. Etichetele sunt orientative: salatele, supele, porțiile pentru copii și kiturile pot necesita reguli suplimentare. Jaxx rămâne neclasificat deoarece secțiunea Kitchen este prea largă. Zero candidați Jaxx nu înseamnă zero mese eligibile.

Lista completă este în candidate-offers.json. Fiecare intrare are offer_id, sursa website declarată și review_status=unverified. Următorul pas este validarea a minimum 50 de oferte, inclusiv reprezentarea Jaxx, nu activarea automată a celor 72.

## Ordinea remedierilor

1. POC-02: rubrică editorială ofertă: tip (masă/gustare/desert/băutură/supliment/kit/necunoscut), eligible_for_poc, motiv, sursă, verificat_la; implicit neaprobat.
2. POC-03: revizuire manuală 50–100 oferte, inclusiv unități, preț și ce include. Separarea necunoscut de absent.
3. POC-04: recomandările POC folosesc doar selecția aprobată când această funcție este activată; catalogul rămâne disponibil, fără ștergeri.
4. POC-05: coordonate și cartiere verificate pentru fiecare locație; nu deducem cartierul numai din numele restaurantului.
5. POC-06: fotografii și ingrediente cu proveniență la nivelul ofertei; fără afirmații de siguranță din date incomplete.

Reproducere: python3 bin/audit_poc_catalog.py. Scriptul suprascrie doar artefactele locale ale auditului; nu scrie în API. Snapshoturile trebuie comparate înaintea unei noi selecții.
