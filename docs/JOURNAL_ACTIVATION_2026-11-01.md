# Activarea contribuțiilor foto — 1 noiembrie 2026

## Stare live

- API: https://api.food.treloc.com.
- `GET /api/journal/capabilities`: HTTP 200, `contractVersion=1`, `contributionsEnabled=true`.
- Verificare manuală: https://api.food.treloc.com/admin/journal, cu autentificarea de administrator existentă.
- Fotografia aleasă este trimisă numai după acord explicit, împreună cu restaurantul, preparatul opțional și data vizitei. Însemnările, notițele private și celelalte fotografii nu sunt sincronizate.
- Fotografiile sunt private în starea `pending`; publicarea necesită aprobare. Autorul poate retrage contribuția și după dezactivarea încărcărilor noi.
- Funcția folosește fluxul deja prezent în aplicația mobilă; nu a fost reconstruită versiunea Android.

## Pachetul publicat

Stack Portainer `175`, endpoint `3`. A fost păstrat stack-ul existent, inclusiv mediul, volumul media, rețelele și portul `127.0.0.1:9152:8080`.

Versiunea live identificată în imagine era `5a5a770ac3534af4a17582341b5d55ae29813dad`. Checkout-ul pregătit al contribuțiilor pornea de la `be568f4`, care include și schimbări separate de vizibilitate și clasificare alimentară. Pentru această activare au fost aplicate numai cele 22 fișiere ale contribuțiilor peste sursa exactă din producție. Celelalte schimbări din checkout nu au fost publicate.

- Imagine: `foodfinder-api:journal-7295dd25bf0c-20261101`.
- Digest: `sha256:bb576ec4711081f4e89c051222c9399b9229a60de9667e7a434c5db58b6d9f5f`.
- SHA-256 al arborelui sursă: `7295dd25bf0c6e0c9ff791fe35d0db64c497274c75bed360a1bf795ef156a626`.
- Imagine anterioară păstrată: `foodfinder-api:poc-batch1-20260914` (`sha256:7ef81942a7faf994c3a9f8d9a13a7940dfb9c7615ebe03d31896a823600c4d7d`).
- Arhiva exactă de build, manifestul fișierelor, rapoartele și logurile testelor sunt păstrate local în `work/journal-rollout-20261101/`, exclus din Git. Arhiva conține numai `Dockerfile`, `pom.xml` și `src`; nu conține secretele de publicare.

## Bază de date și activare

Ținta este exclusiv baza **foodfinder_spring**, în containerul PostgreSQL existent. Checksum-urile migrațiilor V1–V13 au fost comparate cu sursa înaintea publicării. Migrarea aditivă V14 a reușit.

Înainte de migrare a fost creată copia custom-format:

`/var/lib/postgresql/data/foodfinder-backups/journal-7295dd25bf0c-20261101.dump`

Fișierul a fost creat cu permisiuni private. `pg_restore --list` a confirmat 148 intrări; nu s-a făcut un exercițiu de restaurare completă.

Noua imagine a fost pornită inițial cu încărcările dezactivate. După confirmarea sănătății aplicației, a migrării V14 și a numărătorilor catalogului, încărcările au fost activate și aplicația a redevenit `healthy`.

Configurația activă:

| Variabilă | Valoare |
| --- | --- |
| `FOODFINDER_JOURNAL_CONTRIBUTIONS_ENABLED` | `true` |
| `FOODFINDER_JOURNAL_MAX_PENDING` | `500` |
| `FOODFINDER_JOURNAL_MAX_STORED_BYTES` | `536870912` |

Catalogul a păstrat **7 restaurante, 1.299 produse și 1.347 oferte**.

## Verificări

- Checkout-ul pregătit: **275 teste trecute**, fără erori sau teste omise.
- Sursa exactă publicată, pe baza versiunii live: **273 teste trecute**, fără erori sau teste omise. Diferența provine din cele două teste ale schimbărilor separate de vizibilitate, care nu fac parte din această publicare.
- Verificare prin API-ul public HTTPS cu aceleași antete de client ca aplicația mobilă.
- Fotografie sintetică de **2,130,453 bytes**, peste 1 MiB: HTTP 201, stare `pending`; retrimiterea identică: HTTP 200, fără duplicare.
- Starea nu poate fi citită cu tokenul altui autor. Fotografia neaprobată este inaccesibilă prin toate cele trei rute publice de imagine.
- Coada și previzualizarea administratorului funcționează; deciziile de moderare cer CSRF. Metadatele din fotografia sursă au fost eliminate.
- Retragerea autorului este idempotentă; fotografia dispare inclusiv din previzualizarea administratorului, iar `jpeg_bytes` devine NULL.
- Înregistrarea sintetică `07107131-30c3-426a-a868-34b5ae4cf818` rămâne în istoricul de audit cu starea `withdrawn`, fără imagine. Fotografia nu a fost aprobată sau publicată.
- Sănătatea API-ului și catalogul existent au fost verificate după test.

## Oprirea încărcărilor

Pentru oprire controlată se setează `FOODFINDER_JOURNAL_CONTRIBUTIONS_ENABLED=false` în stack și se republică **imaginea nouă compatibilă cu V14**. Consultarea stării și retragerea contribuțiilor existente rămân disponibile.

După primele contribuții, imaginea veche nu recunoaște noua valoare `USER_CONTRIBUTED` a fotografiilor. Revenirea la codul anterior sau restaurarea copiei bazei de date necesită un plan care păstrează contribuțiile primite între timp; nu reprezintă mecanismul obișnuit de dezactivare.
