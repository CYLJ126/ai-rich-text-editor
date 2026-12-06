"""Plan and check login-name-owned tags, sticky notes, and their relationships."""
from collections import Counter
from dataclasses import dataclass, field

from plan import read

TAGS = "arte_base_tag"
NOTES = "arte_dw_sticky"
LINKS = "arte_base_tag_relation"
TAG_COLUMNS = "id name status order_id description father_id create_by update_by create_time update_time".split()
NOTE_COLUMNS = """id title order_id fold_Flag show_type width height content theme_color create_by update_by
                  start_date end_date create_time update_time status""".split()
LINK_COLUMNS = "id tag_type tag_id source_id".split()


@dataclass
class PersonalRow:
    source_id: int
    target_id: int
    fields: dict


@dataclass
class PersonalData:
    tags: list[PersonalRow] = field(default_factory=list)
    notes: list[PersonalRow] = field(default_factory=list)
    links: list[PersonalRow] = field(default_factory=list)

    def tables(self):
        return ((TAGS, self.tags), (NOTES, self.notes), (LINKS, self.links))

    def counts(self):
        return {"personal_tags": len(self.tags), "sticky_notes": len(self.notes), "sticky_tag_links": len(self.links)}

    def mappings(self):
        return {table: [{"source_id": row.source_id, "target_id": row.target_id} for row in rows]
                for table, rows in self.tables() if rows}

    def verify(self, store):
        verified = Counter()
        for (table, rows), key in zip(self.tables(), self.counts()):
            for row in rows:
                found = store.get(table, {"id": row.target_id})
                normalized = {} if found is None else {name.casefold(): value for name, value in found.items()}
                if found is not None and all(normalized.get(name.casefold()) == value
                                             for name, value in row.fields.items()):
                    verified[key] += 1
                else:
                    store.planner.issue(table, row.source_id, "target personal data row is missing or differs",
                                        target_id=row.target_id)
        return {key: verified[key] for key in self.counts()}


def enabled_tables(modules):
    result = {}
    if modules["personalTags"]:
        result[TAGS] = TAG_COLUMNS
    if modules["stickyNotes"]:
        result[NOTES] = NOTE_COLUMNS
    if len(result) == 2:
        result[LINKS] = LINK_COLUMNS
    return result


def plan_personal_data(planner, accounts, modules):
    enabled = enabled_tables(modules)
    result = PersonalData()
    if not enabled:
        return result
    mapping = planner.options["personalData"]["idMappings"]
    source = {}
    target = {}
    for table, columns in enabled.items():
        source[table] = {row["id"]: row for row in planner.source_rows(table, columns)}
        target[table] = {row["id"]: row for row in read(planner.target, planner.dst, table, columns)}
    planned_ids = {table: {} for table in enabled}

    def issue(table, row, reason, **details):
        planner.issue(table, row["id"], reason, **details)

    def fields_for_owner(row):
        fields = {key: val for key, val in row.items() if key != "id"}
        for name in ("create_by", "update_by"):
            mapped = accounts.get(row[name])
            if mapped:
                fields[name] = mapped["target_name"]
        return fields

    def add(table, row, fields, existing_key=None):
        wanted_id = mapping.get(table, {}).get(row["id"], row["id"])
        if existing_key is not None:
            explicit = row["id"] in mapping.get(table, {})
            if explicit and existing_key != wanted_id:
                issue(table, row, "existing sticky tag association uses a different explicitly mapped ID",
                      target_id=existing_key)
                return None
            wanted_id = existing_key
        if not 0 < wanted_id < 2**31:
            issue(table, row, "target ID does not fit signed INT", target_id=wanted_id)
            return None
        if wanted_id in planned_ids[table]:
            issue(table, row, "two selected source rows would share a target ID", target_id=wanted_id)
            return None
        existing = target[table].get(wanted_id)
        if existing is not None and any(existing[key] != value for key, value in fields.items()):
            issue(table, row, "target ID already contains different data; set an explicit ID mapping",
                  target_id=wanted_id)
            return None
        planned_ids[table][wanted_id] = row["id"]
        return PersonalRow(row["id"], wanted_id, fields)

    tag_map = {}
    if TAGS in enabled:
        tags = source[TAGS]
        excluded = set(planner.options["exclude"].get(TAGS, ()))
        # Traverse the path iteratively. There is no recursive depth limit in the legacy table.
        visited = set()
        for row in tags.values():
            if row["create_by"] not in accounts:
                planner.skipped["personal_tag:owner_outside_scope"] += 1
                continue
            if row["id"] in visited:
                continue
            path = []
            traversed = set()
            current = row
            parent = None
            invalid = False
            while current and current["id"] not in visited:
                tag_id = current["id"]
                if tag_id in traversed:
                    issue(TAGS, current, "cycle in personal tag ancestry")
                    invalid = True
                    break
                path.append(current)
                traversed.add(tag_id)
                parent_id = current["father_id"]
                if not parent_id:
                    break
                if parent_id in excluded:
                    planner.skipped["personal_tag:ancestor_excluded"] += 1
                    invalid = True
                    break
                ancestor = tags.get(parent_id)
                if ancestor is None or ancestor["create_by"] != current["create_by"]:
                    issue(TAGS, current, "missing or differently owned personal tag parent", parent_id=parent_id)
                    invalid = True
                    break
                current = ancestor
                parent = tag_map.get(parent_id)
                if parent_id in visited and parent is None:
                    planner.skipped["personal_tag:ancestor_unavailable"] += 1
                    invalid = True
            visited.update(traversed)
            if invalid:
                continue
            for item in reversed(path):
                fields = fields_for_owner(item)
                fields["father_id"] = parent.target_id if parent is not None else None
                planned = add(TAGS, item, fields)
                if planned is None:
                    break
                result.tags.append(planned)
                tag_map[item["id"]] = planned
                parent = planned

    note_map = {}
    if NOTES in enabled:
        for row in source[NOTES].values():
            if row["create_by"] not in accounts:
                planner.skipped["sticky_note:owner_outside_scope"] += 1
                continue
            fields = fields_for_owner(row)
            planned = add(NOTES, row, fields)
            if planned is not None:
                result.notes.append(planned)
                note_map[row["id"]] = planned

    if LINKS in enabled:
        natural_keys = {(row["source_id"], row["tag_id"]): row for row in target[LINKS].values()}
        planned_pairs = set()
        excluded_tags = set(planner.options["exclude"].get(TAGS, ()))
        for row in source[LINKS].values():
            if row["tag_type"] != "sticky":
                planner.skipped["sticky_tag_link:other_resource_type"] += 1
                continue
            note = note_map.get(row["source_id"])
            if note is None:
                planner.skipped["sticky_tag_link:note_not_selected"] += 1
                if row["source_id"] not in source[NOTES] and row["source_id"] not in planner.options["exclude"].get(NOTES, ()):
                    planner.warnings.append({"table": LINKS, "source_id": row["id"], "reason": "missing legacy sticky note"})
                continue
            tag = tag_map.get(row["tag_id"])
            expected_tag = source[TAGS].get(row["tag_id"])
            if expected_tag is None:
                if row["tag_id"] in excluded_tags:
                    planner.skipped["sticky_tag_link:tag_excluded"] += 1
                else:
                    planner.skipped["sticky_tag_link:missing_legacy_tag"] += 1
                    planner.warnings.append({"table": LINKS, "source_id": row["id"], "reason": "missing legacy personal tag"})
                continue
            if expected_tag["create_by"] != source[NOTES][row["source_id"]]["create_by"]:
                planner.skipped["sticky_tag_link:different_owners"] += 1
                planner.warnings.append({"table": LINKS, "source_id": row["id"], "reason": "tag and sticky note have different owners"})
                continue
            if tag is None:
                planner.skipped["sticky_tag_link:tag_not_selected"] += 1
                continue
            pair = note.target_id, tag.target_id
            if pair in planned_pairs:
                issue(LINKS, row, "duplicate sticky tag association in the source")
                continue
            existing = natural_keys.get(pair)
            if existing is not None and existing["tag_type"] != "sticky":
                issue(LINKS, row, "target note and tag pair is already bound to a different resource type")
                continue
            fields = {"tag_type": "sticky", "source_id": pair[0], "tag_id": pair[1]}
            planned = add(LINKS, row, fields, existing["id"] if existing else None)
            if planned is not None:
                planned_pairs.add(pair)
                result.links.append(planned)

    for table, rows in result.tables():
        if table not in enabled:
            continue
        for ident in sorted(set(mapping.get(table, {})) - {row.source_id for row in rows}):
            # An unused explicit mapping can also follow an explicit row exclusion.
            planner.warnings.append({"table": table, "source_id": ident, "reason": "ID mapping was not used"})
    return result
