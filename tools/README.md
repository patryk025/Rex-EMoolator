# tools

Narzędzia deweloperskie i diagnostyczne. Nie są częścią budowanej aplikacji.

| Narzędzie | Do czego służy |
|---|---|
| `trace-viewer/` | desktopowa przeglądarka nagrań `rex-trace`: historia instrukcji, stos, AST i stan przed/po. Uruchom `python tools/trace-viewer/viewer.py`. |
| `check_docs_links.py` | audyt linków w `docs/` — martwe pliki i kotwice, kolizje slugów, linki celujące w spis typów zamiast w stronę typu. Uruchamiaj Pythonem ze środowiska dokumentacji (`docs/requirements.txt`); `--site KATALOG` weryfikuje wyrenderowany serwis zamiast źródeł. |
| `update_compatibility_docs.py` | przenosi dostępność API z zewnętrznego eksportu compat/1 JSON do referencji typów i generuje `docs/compatibility-audit.md`. |
| `piklib8-probe/` | sonda do `PIKLIB8.DLL` używana przy odtwarzaniu zachowań oryginalnego silnika. |
| `pikhost/` | 32-bitowy host uruchamiający prawdziwy interpreter skryptów z oryginalnych DLL-ek (PIKLIB 7.2/8, BlooMoo) bez gry. |
| `physhost/` | 32-bitowy host oryginalnych bibliotek fizycznych bez silnika. Jeden `physhost.exe` rozpoznaje podaną bibliotekę po eksportach i oddaje ją właściwemu modułowi: `sekai.cpp` dla `Sekai.dll` (ODE, obiekt `WORLD`) — metody `ISekai` po nazwie, wirtualny zegar, zrzut ciał ODE, kontaktów i zawiasów; `newton.cpp` dla `Newton.dll` (Newton 1.32, obiekt `INERTIA`) — funkcje biblioteki po nazwie, jej callbacki, zrzut ciał i kontaktów. Komendy modułu są opisane w nagłówku jego pliku. `physcases.py` nagrywa mikroscenariusze z `cases/` (spadek, odbicie, tarcie, pochylnia, zawiasy, tłumienie…) do `results/` — to wzorzec zachowania oryginału. |
| `crosscheck/` | przypadki testowe puszczane przez wszystkie wersje silnika (`pikhost`) i porównywane z emulatorem (`gradlew :core:crosscheck`). Wyniki silników trzyma `engine-results.json`. |
| `crosscheck/viewer.py` | desktopowy podgląd manifestu pikhosta: wyszukiwanie, filtry silników/statusów/różnic, grupy wyników, CNV i wartości po krokach. Uruchom `python tools/crosscheck/viewer.py` (opcjonalnie podaj ścieżkę do innego manifestu JSON). Wymaga Pythona z Tkinter, bez dodatkowych pakietów. |
| `riwc_physics_trace_frida.js` | skrypt Fridy zrzucający przebieg fizyki z oryginalnej gry (por. `PhysicsTraceWriter`). |
