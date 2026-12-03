#!/usr/bin/env python3
"""Browse pikhost crosscheck manifests: python tools/crosscheck/viewer.py [manifest.json]."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import tkinter as tk
from tkinter import filedialog, messagebox, ttk


DEFAULT = Path(__file__).with_name("engine-results.json")
MODES = ("Wszystkie", "Różne wyniki", "crash", "timeout", "error", "ok", "Brak wyników")


def visible_groups(case, engine):
    return [g for g in case.get("results", []) if not engine or engine in g["engines"]]


def matches(case, query, mode, engine):
    groups = visible_groups(case, engine)
    haystack = " ".join(str(case.get(k, "")) for k in ("id", "description", "tags", "source", "cnv", "steps")).casefold()
    if any(word not in haystack for word in query.casefold().split()):
        return False
    if engine and not groups:
        return mode == "Brak wyników"
    if mode == "Różne wyniki":
        return len(case.get("results", [])) > 1
    if mode == "Brak wyników":
        return not groups
    return mode == "Wszystkie" or any(g.get("status") == mode for g in groups)


def pretty(value):
    return json.dumps(value, ensure_ascii=False, indent=2)


class Viewer(tk.Tk):
    def __init__(self, path):
        super().__init__()
        self.title("Pikhost · Manifest Viewer")
        self.geometry("1450x900")
        self.minsize(1000, 650)
        self.data = {"cases": [], "engines": {}}
        self.path = path
        self.groups = []
        self.job = None
        style = ttk.Style(self)
        style.theme_use("clam")
        style.configure(".", background="#1d2330", foreground="#dce4ef", fieldbackground="#141821", font=("Segoe UI", 10))
        style.configure("Treeview", background="#141821", fieldbackground="#141821", rowheight=27)
        style.configure("Treeview.Heading", background="#273246", padding=6)
        style.map("Treeview", background=[("selected", "#245c70")], foreground=[("selected", "white")])
        style.configure("TButton", padding=7)
        style.configure("TNotebook.Tab", padding=(12, 7))
        bar = ttk.Frame(self, padding=12)
        bar.pack(fill="x")
        ttk.Button(bar, text="Otwórz manifest…", command=self.open_file).pack(side="left")
        ttk.Button(bar, text="Odśwież", command=lambda: self.load(self.path)).pack(side="left", padx=8)
        self.summary = ttk.Label(bar)
        self.summary.pack(side="left", padx=12)
        filters = ttk.Frame(self, padding=(12, 0, 12, 12))
        filters.pack(fill="x")
        ttk.Label(filters, text="Szukaj").pack(side="left")
        self.query = tk.StringVar()
        ttk.Entry(filters, textvariable=self.query, width=35).pack(side="left", padx=8)
        self.mode = tk.StringVar(value=MODES[0])
        ttk.Combobox(filters, textvariable=self.mode, values=MODES, state="readonly", width=18).pack(side="left", padx=8)
        self.engine = tk.StringVar(value="Wszystkie silniki")
        self.engine_box = ttk.Combobox(filters, textvariable=self.engine, state="readonly", width=65)
        self.engine_box.pack(side="left", fill="x", expand=True)
        for variable in (self.query, self.mode, self.engine):
            variable.trace_add("write", self.schedule_filter)
        panes = ttk.Panedwindow(self, orient="horizontal")
        panes.pack(fill="both", expand=True, padx=12)
        left = ttk.Frame(panes)
        right = ttk.Frame(panes)
        panes.add(left, weight=2)
        panes.add(right, weight=3)
        self.cases = self.tree(left, ("Przypadek", "Grupy", "Status"), (340, 55, 140))
        self.cases.bind("<<TreeviewSelect>>", self.select_case)
        self.heading = ttk.Label(right, text="Wybierz przypadek", wraplength=800, padding=10)
        self.heading.pack(fill="x")
        self.group_tree = self.tree(right, ("Grupa", "Status", "Silniki / gry"), (60, 85, 550), height=5)
        self.group_tree.bind("<<TreeviewSelect>>", self.select_group)
        tabs = ttk.Notebook(right)
        tabs.pack(fill="both", expand=True, pady=8)
        self.output = self.text_tab(tabs, "Wynik i kroki")
        self.cnv = self.text_tab(tabs, "CNV i pliki")
        self.raw = self.text_tab(tabs, "JSON grupy")
        self.footer = ttk.Label(self, padding=10)
        self.footer.pack(fill="x")
        self.engine_ids = {"Wszystkie silniki": ""}
        self.bind("<Control-o>", lambda _: self.open_file())
        self.after(50, lambda: self.load(path))

    def tree(self, parent, columns, widths, height=20):
        frame = ttk.Frame(parent)
        frame.pack(fill="both", expand=height == 20)
        tree = ttk.Treeview(frame, columns=columns, show="headings", selectmode="browse", height=height)
        for column, width in zip(columns, widths):
            tree.heading(column, text=column)
            tree.column(column, width=width, minwidth=40)
        scroll = ttk.Scrollbar(frame, orient="vertical", command=tree.yview)
        tree.configure(yscrollcommand=scroll.set)
        scroll.pack(side="right", fill="y")
        tree.pack(fill="both", expand=True)
        return tree

    def text_tab(self, tabs, name):
        frame = ttk.Frame(tabs)
        tabs.add(frame, text=name)
        text = tk.Text(frame, wrap="word", bg="#141821", fg="#dce4ef", insertbackground="white", font=("Consolas", 11), relief="flat", padx=14, pady=12)
        scroll = ttk.Scrollbar(frame, command=text.yview)
        text.configure(yscrollcommand=scroll.set, state="disabled")
        scroll.pack(side="right", fill="y")
        text.pack(fill="both", expand=True)
        return text

    def write(self, widget, content):
        widget.configure(state="normal")
        widget.delete("1.0", "end")
        widget.insert("1.0", content)
        widget.configure(state="disabled")

    def open_file(self):
        path = filedialog.askopenfilename(filetypes=[("Manifest JSON", "*.json"), ("Wszystkie pliki", "*.*")])
        if path:
            self.load(Path(path))

    def load(self, path):
        try:
            data = json.loads(Path(path).read_text(encoding="utf-8-sig"))
            if data.get("format") != 1 or not isinstance(data.get("cases"), list) or not isinstance(data.get("engines"), dict):
                raise ValueError("Oczekiwano manifestu crosscheck w formacie 1.")
            for case in data["cases"]:
                if not isinstance(case.get("id"), str) or not isinstance(case.get("results", []), list):
                    raise ValueError("Niepoprawny przypadek w manifeście.")
                for group in case.get("results", []):
                    if not isinstance(group.get("engines"), list) or not isinstance(group.get("steps", []), list):
                        raise ValueError("Niepoprawna grupa wyników.")
            labels = {"Wszystkie silniki": ""}
            for key, engine in data["engines"].items():
                label = f"{key} · {', '.join(engine.get('games', []))}"
                if engine.get("unsupported"):
                    label += " [unsupported]"
                labels[label] = key
        except (OSError, ValueError, TypeError, AttributeError) as error:
            messagebox.showerror("Nie można otworzyć manifestu", str(error))
            return
        self.data, self.path, self.engine_ids = data, Path(path), labels
        self.engine_box.configure(values=list(labels))
        self.engine.set("Wszystkie silniki")
        self.summary.configure(text=f"{len(data['cases'])} przypadków · {len(data['engines'])} silników · {data.get('generated', 'brak daty')}")
        self.title(f"Pikhost · {self.path}")
        self.filter_cases()

    def schedule_filter(self, *_):
        if self.job:
            self.after_cancel(self.job)
        self.job = self.after(180, self.filter_cases)

    def filter_cases(self):
        if self.job:
            self.after_cancel(self.job)
            self.job = None
        selected = self.cases.selection()
        self.cases.delete(*self.cases.get_children())
        engine = self.engine_ids.get(self.engine.get(), "")
        for index, case in enumerate(self.data["cases"]):
            if matches(case, self.query.get(), self.mode.get(), engine):
                groups = visible_groups(case, engine)
                statuses = ", ".join(sorted({g.get("status", "?") for g in groups})) or "brak"
                self.cases.insert("", "end", iid=str(index), values=(case["id"], len(case.get("results", [])), statuses))
        children = self.cases.get_children()
        self.footer.configure(text=f"Widoczne: {len(children)} / {len(self.data['cases'])} · Grupy = różne wyniki wszystkich silników. Status ok oznacza ukończenie, nie zgodność z emulatorem.")
        self.clear_details()
        if children:
            self.cases.selection_set(selected[0] if selected and selected[0] in children else children[0])

    def clear_details(self):
        self.groups = []
        self.group_tree.delete(*self.group_tree.get_children())
        self.heading.configure(text="Wybierz przypadek")
        for widget in (self.output, self.cnv, self.raw):
            self.write(widget, "")

    def select_case(self, *_):
        selection = self.cases.selection()
        if not selection:
            return
        self.clear_details()
        self.case = self.data["cases"][int(selection[0])]
        case = self.case
        self.heading.configure(text=f"{case['id']}\n{case.get('source', '')} · {', '.join(case.get('tags', []))}\n{case.get('description', '')}")
        self.write(self.cnv, case.get("cnv", "") + ("\n\nPLIKI\n" + pretty(case["files"]) if case.get("files") else ""))
        self.groups = visible_groups(case, self.engine_ids.get(self.engine.get(), ""))
        for index, group in enumerate(self.groups):
            names = [f"{key} ({', '.join(self.data['engines'].get(key, {}).get('games', []))})" for key in group["engines"]]
            self.group_tree.insert("", "end", iid=str(index), values=(index + 1, group.get("status", "?"), " · ".join(names)))
        if self.groups:
            self.group_tree.selection_set("0")
        else:
            self.write(self.output, "Brak zarejestrowanego wyniku dla tego wyboru.\n\n" + pretty({k: v.get("unsupported") for k, v in self.data["engines"].items() if v.get("unsupported")}))

    def select_group(self, *_):
        selection = self.group_tree.selection()
        if not selection or int(selection[0]) >= len(self.groups):
            return
        group = self.groups[int(selection[0])]
        lines = [f"STATUS: {group.get('status', '?')}", "", "SILNIKI"]
        for key in group["engines"]:
            lines.append(f"{key}\n  {', '.join(self.data['engines'].get(key, {}).get('games', []))}")
        for key in ("stage", "error", "crash", "hang", "messages"):
            if key in group:
                lines.extend(["", key.upper(), pretty(group[key])])
        lines.extend(["", "STAN POCZĄTKOWY", pretty(group.get("initial", {}))])
        previous = group.get("initial", {})
        for index, step in enumerate(group.get("steps", [])):
            commands = self.case.get("steps", [])
            command = commands[index] if index < len(commands) else "(brak instrukcji)"
            lines.extend(["", f"KROK {index + 1} · {command}", f"Zwrot: {pretty(step.get('result'))}"])
            state = step.get("state", {})
            for name, value in state.items():
                changed = name not in previous or previous[name] != value
                lines.append(f"{'●' if changed else '·'} {name}: {pretty(value)}")
            previous = state
        lines.extend(["", "● zmiana względem poprzedniego stanu · bez zmiany", "Numery kroków w tym widoku zaczynają się od 1; pole stage zachowuje numerację manifestu od 0."])
        self.write(self.output, "\n".join(lines))
        self.write(self.raw, pretty(group))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", nargs="?", type=Path, default=DEFAULT)
    Viewer(parser.parse_args().manifest).mainloop()
