-- POC batch 1. Default is a dry run: ROLLBACK. No eligibility filter is activated.
BEGIN;
CREATE TEMP TABLE poc_patch (offer_id bigint PRIMARY KEY, product_key text, restaurant_key text, expected_price numeric, price numeric, description text, weight_text text, weight_grams integer) ON COMMIT DROP;
INSERT INTO poc_patch VALUES
('738','jaxx-buttermilk-fried-chicken','jaxx','63.00','63.0','Savoare crocantă și cremoasă în fiecare mușcătură! Pieptul de pui marinat în chefir, prăjit până la crocant, este însoțit de clasicul Mac and Cheese, alături de o salată coleslaw proaspătă','450 g','450'),
('740','jaxx-rockin-chicken-parm','jaxx','64.00','64.0','Această rețetă aduce o bucată de Italie în inima Americii! Pieptul de pui pane, însoțit de un sos generos de roșii și busuioc, acoperit cu o pătură de grana padano și mozzarella, gratinat la cuptor, este completat perfect de paste tagliata, îmbibate în aceeași sos aromat de roșii și busuioc. O combinație irezistibilă de arome și texturi, ce te va transporta direct în bucătăriile autentice italiene!','350 g','350'),
('741','jaxx-fish-and-chips','jaxx','64.00','64.0','Deliciul nostru constă în șalău pane crocant la exterior și fraged la interior, gătit în friteuză pentru o textură perfectă. Este însoțit de cartofi crocanți, piure fin de mazăre și mentă și un sos tartar pentru o complete experiență gustativă','450 g','450'),
('745','jaxx-mac-cheese-with-bacon-jalape-o','jaxx','47.00','47.0','Brânzeturi cremoase, bacon crocant și jalapeño picant, totul într-o combinație delicioasă ce îți trezește papilele gustative','350 g','350'),
('744','jaxx-classic-caesar-with-chicken','jaxx','56.00','56.0','Savurează o rețetă clasică de salată Caesar, cu un dressing rafinat pe bază de anșoa, completată cu bucăți de pui, grana padano, alături de roșii cherry suculente și crutoane crocante. O combinație perfect echilibrată între aromele bogate și texturi crocante, care îți va încânta simțurile și îți va satisface pofta','320 g','320'),
('1498','tortelli-lasagna','tortelli','73.00','73.0','Straturi de paste proaspete, umplute cu Pulled Pork si ragu de vită și porc, sos béchamel, mozzarella și sos pomodoro

origine: Emilia - Romagna','500g','500'),
('1499','tortelli-campanelle-con-pollo-e-funghi','tortelli','67.00','67.0','Paste scurte trase la tigaie cu pui, mix de ciuperci, într-un sos de smântână, cu sos pomodoro, sos de hribi, usturoi, pătrunjel, gratinate la cuptor cu mix de brânzeturi.','470g','470'),
('1500','tortelli-campanelle-alla-salsiccia-e-melanzane','tortelli','64.00','64.0','Paste scurte trase la tigaie cu sos de usturoi, sos pomodoro, salsiccia , vinete, Pecorino și busuioc, gratinate la cuptor cu mix de brânzeturi.','500 gr','500'),
('1476','tortelli-campanelle-funghi-alla-milanesse','tortelli','73.00','73.0','Paste scurte trase la tigaie cu sos de usturoi, sos alfredo, mix de ciuperci și pătrunjel, cu un șnițel de pui.','550 gr','550'),
('1477','tortelli-paccheri-alla-vodka-con-n-duja','tortelli','60.00','60.0','Paste scurte trase la tigaie într-un sos de pomodoro, vodka și usturoi, cu Pancetta, ceapă, Gran Cucina, Grana Padano , N`duja și pătrunjel','420 gr','420'),
('1478','tortelli-tagliatelle-milanese-alfredo','tortelli','68.00','68.0','Paste lungi trase la tigaie, într-un sos alfredo, cu șnițel de pui și pătrunjel','520 g','520'),
('1489','tortelli-spaghetti-cacio-e-pepe-al-tartufo','tortelli','46.00','46.0','Paste lungi si subtiri, trase la tigaie cu Pecorino, crema de trufe si mult piper negru.','350 gr','350'),
('1490','tortelli-spaghetti-aglio-olio-e-peperoncino-picant','tortelli','38.00','38.0','Paste lungi și subțiri, trase la tigaie într-un sos de ulei de măsline, usturoi, ardei iute și pătrunjel.

origine: Campania - Calabria','320g','320'),
('1491','tortelli-gnocchi-pomodoro-e-stracciatella','tortelli','56.00','56.0','Paste scurte cu cartof, servite într-un sos de pomodoro cu roșii cherry, usturoi, busuioc completat cu straciatella

origine: Campania','430 g','430'),
('1492','tortelli-gnocchi-pesto-e-stracciatella','tortelli','53.00','53.0','Paste scurte cu cartof, trase la tigaie într-un sos de pesto cu busuioc, straciatella si mix de semințe','420 g','420'),
('1493','tortelli-gnocchi-n-duja-e-stracciatella','tortelli','58.00','58.0','Paste scurte cu cartofi, trase la tigaie într-un sos de pomodoro și sos de usturoi, cu vinete, n duja, busuioc, Pecorino si straciatellla.','480 gr','480'),
('1473','tortelli-fusilli-funghi','tortelli','53.00','53.0','Paste scurte fara ou, servite într-un sos de pomodoro cu mix de ciuperci, sos de usturoi si patrunjel','420g','420'),
('1474','tortelli-fusili-pomodoro','tortelli','44.00','44.0','Paste scurte, servite într-un sos de pomodoro cu roșii cherry, usturoi si busuioc .','370 gr','370'),
('1475','tortelli-fusilli-verdure','tortelli','42.00','42.0','Paste scurte trase la tigaie într-un sos de usturoi,  ceapă, zucchini, vinete , roșii cherry, spanac, măsline Kalamata, busuioc și suc de lămâie','430 g','430'),
('1495','tortelli-ravioli-ai-funghi-con-burro-e-timo','tortelli','61.00','61.0','Paste umplute cu ciuperci, ricotta si Grana Padano, într-un sos de unt, cimbrisor, ulei de măsline și coajă de lămâie','320 gr','320'),
('1497','tortelli-mezzelune-al-tartufo','tortelli','68.00','68.0','Paste umplute cu ricotta si crema de trufe , într‑un sos alb de Grana Padano cu guanciale, sparanghel și usturoi.','410g','410'),
('1571','roata-faget-omlet-cu-ca-caval','roata-faget','22.00','22','Două ouă, cașcaval, legume proaspete',NULL,NULL),
('1573','roata-faget-omlet-cu-unc-i-ca-caval','roata-faget','24.00','24','Două ouă, șuncă, cașcaval, legume proaspete',NULL,NULL),
('1576','roata-faget-ochiuri-cu-bacon','roata-faget','24.00','24','Două ouă, bacon, legume proaspete',NULL,NULL),
('1577','roata-faget-ciorb-de-burt','roata-faget','30.00','30','Ciorbă de burtă tradițională','300/100 g',NULL),
('1578','roata-faget-ciorb-de-varz-acr-cu-afum-tur','roata-faget','27.00','27','Cu afumătură','400 g','400'),
('1580','roata-faget-ciorb-de-fasole-cu-ciolan-afumat','roata-faget','28.00','28','Cu ciolan afumat','360/70 g',NULL),
('1619','roata-faget-penne-carbonara','roata-faget','38.00','36','Paste, bacon, smântână dulce, ou, parmezan','400 g','400'),
('1618','roata-faget-penne-cu-pui-i-hribi','roata-faget','36.00','38','Paste, pui, hribi, smântână dulce, parmezan','400 g','400'),
('1620','roata-faget-penne-bolognese','roata-faget','36.00','36','Paste, pulpă de roșii, ragu de vită, busuioc, parmezan','400 g','400'),
('1621','roata-faget-penne-amatriciana','roata-faget','34.00','34','Paste, bacon, pulpă de roșii, ceapă, usturoi, busuioc, parmezan','400 g','400');
DO $$ BEGIN IF (SELECT count(*) FROM poc_patch s JOIN menu_item mi ON mi.id=s.offer_id JOIN product p ON p.id=mi.product_id AND p.product_key=s.product_key JOIN restaurant r ON r.id=mi.restaurant_id AND r.restaurant_key=s.restaurant_key WHERE mi.price IS NOT DISTINCT FROM s.expected_price) <> (SELECT count(*) FROM poc_patch) THEN RAISE EXCEPTION 'Catalog differs from snapshot; review before import'; END IF; END $$;
UPDATE product p SET description=s.description, weight_text=s.weight_text, weight_grams=s.weight_grams, updated_at=now() FROM poc_patch s WHERE p.product_key=s.product_key;
UPDATE menu_item mi SET price=s.price, updated_at=now() FROM poc_patch s WHERE mi.id=s.offer_id;
SELECT s.product_key, mi.id AS offer_id, mi.price, p.weight_text FROM poc_patch s JOIN menu_item mi ON mi.id=s.offer_id JOIN product p ON p.id=mi.product_id ORDER BY s.restaurant_key,s.product_key;
ROLLBACK;
