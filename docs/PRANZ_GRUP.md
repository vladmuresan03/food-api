# Prânz în grup

Din `/pranz`, „Alege în grup” deschide `/grup/nou` cu data afișată. „Propune în grup” pornește de la localul și meniul de pe card. Se pot propune între unul și trei localuri distincte, fiecare cu o ofertă. Sunt acceptate între 2 și 30 de răspunsuri, inclusiv cel al organizatorului.

## Cum se ia decizia

1. Organizatorul alege ziua, ora plecării în Cluj și, opțional, locul de întâlnire. Verifică selecția și creează linkul. Crearea nu înregistrează automat un vot.
2. Fiecare invitat deschide același link, introduce un nume sau pseudonim și bifează toate localurile acceptabile. „Pas” e un răspuns explicit. Participanții își pot actualiza votul din browserul folosit inițial.
3. După primul vot pozitiv (sau când răspund toți), organizatorul poate confirma oricând un local aflat pe primul loc. La egalitate, poate alege dintre cele aflate pe primul loc. Dacă toate voturile sunt „Pas”, grupul poate revizui răspunsurile sau crea o altă propunere.
4. Confirmarea închide votul. Toate paginile deschise afișează rezultatul la următoarea actualizare, în mod normal în 7 secunde. Mesajul poate fi distribuit sau copiat. FoodFinder nu face rezervări.

## Date și intervale

`LunchOptions` folosește ofertele publicate pentru data exactă din catalogul de prânz, de astăzi până peste șase zile. Filtrele de preț și preferințe se aplică aceleiași oferte. Prețurile necunoscute sunt excluse din filtrul de buget. Ora reprezintă plecarea. Când există un singur interval clar de servire, o plecare la sau după ora de închidere este respinsă. Un program incomplet nu garantează disponibilitatea. Pentru cină este necesară o sursă de oferte și intervale de seară.

La creare, serverul verifică din nou ofertele și păstrează o copie a variantelor afișate grupului. O actualizare ulterioară a meniului nu mută voturile. Scrierile se serializează pe propunere. Confirmarea verifică și versiunea rezultatului văzut de organizator.

## Publicare și verificare

- Migrarea Flyway V17 adaugă trei tabele. Proxy-ul trebuie să trimită `/grup` și `/grup/**`, inclusiv fișierele statice, la aceeași aplicație Spring care servește `/pranz`. Paginile și datele de vot sunt private pentru cache.
- Cookie-ul `ff_group` este HttpOnly, SameSite=Lax și Secure implicit. Pentru dezvoltare pe HTTP local se poate folosi `FOODFINDER_PERSONAL_SECURE_COOKIE=false`. Cererile POST folosesc tokenul CSRF al sesiunii Spring.
- Oricine are linkul poate vedea detaliile întâlnirii, numele și voturile. Identitatea este legată de browser. Ștergerea cookie-ului pierde dreptul de editare sau confirmare. Un browser diferit poate vota separat. Serverul păstrează amprente distincte pentru fiecare propunere.
- Votarea se oprește la ora plecării. Linkul expiră la miezul nopții după masă în fusul Europe/Bucharest. Curățarea orară șterge propunerile expirate împreună cu ofertele și voturile lor.

Testul HTTP cu Spring MVC, Thymeleaf și H2 în modul PostgreSQL rulează cu `mvn -Dtest=MealPollWebTest test`. Pentru verificarea catalogului real și a migrărilor cu PostgreSQL prin Testcontainers se folosește `mvn -Dtest=MealPollPostgresTest,DailyMenuTest test`.

Pentru verificarea în două browsere, creează un grup de două persoane și două localuri. Votează ambele din primul browser, apoi unul din al doilea. Verifică dacă primul vede alegerea comună, confirmă locul și verifică dacă al doilea afișează aceeași decizie și votul închis.
