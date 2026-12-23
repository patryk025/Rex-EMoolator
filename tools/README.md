# tools

Narzędzia deweloperskie i diagnostyczne. Nie są częścią budowanej aplikacji.

| Narzędzie | Do czego służy |
|---|---|
| `trace-viewer/` | desktopowa przeglądarka nagrań `rex-trace`: historia instrukcji, stos, AST i stan przed/po. Uruchom `python tools/trace-viewer/viewer.py`. |
| `check_docs_links.py` | audyt linków w `docs/` — martwe pliki i kotwice, kolizje slugów, linki celujące w spis typów zamiast w stronę typu. Uruchamiaj Pythonem ze środowiska dokumentacji (`docs/requirements.txt`); `--site KATALOG` weryfikuje wyrenderowany serwis zamiast źródeł. |
| `update_compatibility_docs.py` | przenosi dostępność API z zewnętrznego eksportu compat/1 JSON do referencji typów i generuje `docs/compatibility-audit.md`. |
| `piklib8-probe/` | sonda do `PIKLIB8.DLL` używana przy odtwarzaniu zachowań oryginalnego silnika. |
| `pikhost/` | 32-bitowy host uruchamiający prawdziwy interpreter skryptów z oryginalnych DLL-ek (PIKLIB 6.1–8, BlooMoo) bez gry. |
| `crosscheck/` | przypadki testowe puszczane przez wszystkie wersje silnika (`pikhost`) i porównywane z emulatorem (`gradlew :core:crosscheck`). Wyniki silników trzyma `engine-results.json`. |
| `crosscheck/viewer.py` | desktopowy podgląd manifestu pikhosta: wyszukiwanie, filtry silników/statusów/różnic, grupy wyników, CNV i wartości po krokach. Uruchom `python tools/crosscheck/viewer.py` (opcjonalnie podaj ścieżkę do innego manifestu JSON). Wymaga Pythona z Tkinter, bez dodatkowych pakietów. |
| `refresh_method_map.py` | odświeża mapę metod i wyniki crosschecku w dokumentacji oraz mapę w README. Po `gradlew :core:crosscheck` uruchom `python tools/refresh_method_map.py --atlas ŚCIEŻKA` (repozytorium Aidem-Media-DLL-Analysis). Opisy różnic są w `crosscheck/differences.toml`; skrypt mówi, której metodzie brakuje opisu. |
| `riwc_physics_trace_frida.js` | skrypt Fridy zrzucający przebieg fizyki z oryginalnej gry (por. `PhysicsTraceWriter`). |
