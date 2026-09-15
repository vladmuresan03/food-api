# Corecții înainte de publicarea lotului 2

Rutele legacy /api/restaurants, detaliile restaurantelor, listele de meniuri, meniurile, lista produselor și detaliile produselor respectă acum stările de publicare. Produsele sunt vizibile doar dacă sunt ACTIVE, aparțin unui restaurant ACTIVE și apar într-un meniu PUBLISHED. Aparițiile, prețurile și filtrele de secțiune/disponibilitate nu folosesc meniuri draft. Solicitarea explicită status=DRAFT/ARCHIVED în lista publică nu expune restaurante ascunse.

DietaryClassifier nu mai deduce potrivirea pozitivă pentru diete din absența codurilor de alergeni. În DTO-ul legacy dietary, null înseamnă necunoscut, iar false înseamnă că un ingredient/cod/tag declarat exclude dieta. Afirmațiile pozitive necesită modelul de dovezi v1. Consumatorii vechi care presupun booleeni nenuli trebuie să accepte null înainte de publicare. Aplicația KMP folosește /v1, nu acest DTO legacy.

Aceste modificări nu publică lotul 2, nu importă ingrediente și nu clasifică automat locațiile. Express Chef rămâne exclus din selecția de mers la restaurant conform instrucțiunii utilizatorului; sarcina de clasificare MiniMax se urmărește separat.

Validare: 257 teste trecute, zero erori și zero omise, pe un cluster PostgreSQL 17 izolat. Regresiile acoperă status explicit, părinte nepublicat, produs draft/arhivat, produs numai în meniu draft, preț draft și absența dovezilor dietetice. Codul nu a fost încă publicat; baza de import a MiniMax nu a fost modificată.
