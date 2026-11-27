# Selecție POC — lot 1

31 preparate cu potrivire unică în snapshotul catalogului: {'jaxx': 5, 'roata-faget': 10, 'tortelli': 16}.
6 potriviri absente sau multiple în deferred.json; nu sunt actualizate automat.

selection.json păstrează datele extrase, URL-ul/locatorul sursei și identitatea ofertei existente. Sunt candidați pentru testarea POC, nu date confirmate de restaurant. Lipsa gramajului rămâne necunoscută; cantitățile compuse nu sunt reduse la un gramaj inventat. Nu se adaugă afirmații despre alergeni sau diete.

preview-update.sql este o actualizare punctuală a prețului, descrierii și porției. Verifică identitățile și prețurile vechi înainte de orice modificare, rulează într-o tranzacție și termină implicit cu ROLLBACK. A fost verificat pe copia restaurată a bazei de producție. Nu creează produse și nu activează selecția în recomandări. Descrierea/porția aparțin produsului existent și vor fi vizibile în toate ofertele lui dacă actualizarea este ulterior aplicată.

Lotul a fost aplicat în producție și selecția a fost activată în serviciul public. Sursele originale sunt în /Users/vladm/dev/projects/foodfinder-menu-research/sources/.

## Verificare și activare — 2026-09-14

Actualizarea a fost executată cu ROLLBACK pe o bază temporară restaurată integral dintr-un backup nou al producției. S-au actualizat 31 de produse și 31 de oferte; amprentele tabelelor product și menu_item au rămas identice după ROLLBACK. Baza temporară a fost eliminată.
Backup înainte de lot: /var/lib/postgresql/data/foodfinder-backups/poc-batch1-before-20260914.dump, în containerul PostgreSQL.

apply-update.sql este varianta cu COMMIT, cu aceleași verificări de identitate/preț. selection.env configurează FOODFINDER_POC_OFFER_IDS: selecția se aplică în căutare, recomandări și calibrare, înaintea restricțiilor existente. Lista necompletată dezactivează filtrul; o listă configurată fără oferte eligibile returnează rezultate goale, fără revenire la catalogul complet. Detaliile și meniurile rămân accesibile prin identificatorii existenți. Configurația folosește ID-urile acestei baze; pentru altă bază se refac potrivirile.

Datele sunt extrase din surse publice, nu confirmate de restaurante. Actualizarea nu adaugă dovezi despre alergeni, diete, program sau coordonate.

Publicare: imagine foodfinder-api:poc-batch1-20260914, commit 5a5a770, container healthy. apply-update.sql executat în producție cu COMMIT. Teste locale: 255, fără erori sau teste omise.

Verificări API public după publicare: health UP; căutarea fără filtre returnează exact cele 31 de ID-uri; recomandări la 20/40/50/80 lei respectă bugetul (20 lei: empty); excluderea tuturor celor 31 returnează exhausted; filtrul vegan nu prezintă preparate fără dovezi; prețurile corectate pentru of_1619 și of_1618 sunt 36.00 și 38.00 lei. Verificarea vizuală în aplicația mobilă rămâne de făcut.
