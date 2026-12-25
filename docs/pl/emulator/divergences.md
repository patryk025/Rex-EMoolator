# Rozbieżności z oryginałem

Źródłem prawdy jest oryginalny silnik, a emulator do niego dąży. Reszta dokumentacji opisuje oryginał, a ta strona zbiera miejsca, w których emulator zachowuje się inaczej.

Lista pochodzi z crosstestów, które uruchamiają te same skrypty na prawdziwych bibliotekach DLL i w emulatorze. Każdą pozycję trzeba jeszcze sprawdzić: test wykrywa różnicę, ale nie mówi, czy jakakolwiek gra na niej polega. Błąd może też leżeć po stronie programu, który uruchamia oryginalne biblioteki.

## Zgodność z poszczególnymi silnikami {#engines}

Każdy przypadek testowy uruchomiony na jednym silniku to jedna para. Liczby w słupkach to procent par.

<div id="crosscheck-families"></div>
<noscript>Wyniki wymagają JavaScriptu.</noscript>

„Bez porównania” oznacza zwykle, że w tym miejscu zawiesił się lub zakończył oryginalny silnik, na przykład przy dzieleniu przez zero.

## Różnice w metodach {#methods}

Metoda jest tu, gdy przynajmniej jeden przypadek wypada inaczej na silniku, który ją ma. Liczba miejsc obejmuje wszystkie wywołania w skryptach gier, a nie tylko te, które trafiają na różnicę.

<div id="crosscheck-differences"></div>

## Czego testy jeszcze nie rozstrzygają {#open}

Słupki pokazują, w ilu miejscach skryptów gier metoda jest wywoływana. Metoda bez wyniku nie ma jeszcze przypadku testowego albo oryginał się w nim wywala. Różnica nie ma ustalonego sprawcy, gdy w jednym kroku testu działa kilka metod naraz.

<div id="crosscheck-queue"></div>

## Metody, których silnik nie miał {#extra}

Emulator wykonuje te metody także na silnikach, które ich nie mają, więc wynik jest inny niż w oryginale.

<div id="crosscheck-extra"></div>

## Różnice w wyrażeniach i zwracanych wartościach

Ta tabela jest prowadzona ręcznie. Stan z 2026-10-24, dla Pikliba 7.2, Pikliba 8 i BlooMoo.

| Obszar | Oryginał | Emulator |
|---|---|---|
| `[x@0]`, `[x%0]` dla `STRING` i `BOOL` | wynikiem jest lewy operand | tekst `NULL` |
| `[x@0]` dla `DOUBLE` | `1.#INF0` | tekst `NULL` |
| `[x@0]`, `[x%0]` dla `INTEGER`, `[x%0]` dla `DOUBLE` | awaria silnika | tekst `NULL` |
| [`INTEGER^DIV(0)`](../reference/INTEGER.md#div), [`INTEGER^MOD(0)`](../reference/INTEGER.md#mod) | awaria silnika | wartość bez zmian |
| [`DOUBLE^DIV(0)`](../reference/DOUBLE.md#div) | zapisuje `1.#INF0` | wartość bez zmian |
| Wartości zwracane przez metody `SET`, `SUB`, `MUL`, `DIV` i podobne | nic | nowa wartość |
| Wynik `RUN` | `STRING`; bez `@RETURN` nic | wartość w oryginalnym typie; bez `@RETURN` tekst `__RETURN__` |
| `*NAZWA^SET([PROC^RUN()+5])`, gdy `PROC` zwraca `2` | `25` | `7` |
| Warunek `5!'5\|\|8>'10&&1'1` | prawda | fałsz |
| Warunek `5+5*2'20\|\|1'2&&1'1` | prawda | fałsz |
| Warunek `2+2'2` w Piklibie 7.2 i 8 | prawda | fałsz |

## Brakujące elementy

- Instrukcje `@FOR`, `@CONTINUE`, `@CREATE`, `@GETAPPLICATIONNAME`, `@GETCURRENTSCENE`, `@MSGBOX`, `@RUNONTIMER` i `@VALUE`.
- Starsze silniki: emulator nie odwzorowuje ograniczeń języka Pikliba 6.1 i 7.1, opisanych w rozdziałach [Skrypty](../engine/scripts.md#petle) i [Arytmetyka](../engine/arithmetic.md#kolejnosc-dzialan).

Pokrycie metod pokazuje [mapa metod](../reference/method-map.md), a po zmianie koloru także wyniki testów.
