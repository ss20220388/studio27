-- Ispravka uplate karticom, porudzbina 1797330719107 (student 64, kurs 7), 15.12.2026.
-- Banka je za istu porudzbinu poslala prvo 404 pa 000; server je upisao samo odbijanje.
-- Pristup kursu (pohadja) i pending_orders su vec ispravni; menja se samo status uplate.
-- Bezbedno za ponovno pokretanje: ako red vise nije 'O', ne menja se nista.

UPDATE platio
SET status = 'P'
WHERE id = 22 AND studentId = 64 AND kursId = 7 AND status = 'O';

SELECT id, kursId, studentId, datumPlacanja, cenaPlacanja, tip, status
FROM platio
WHERE studentId = 64;
