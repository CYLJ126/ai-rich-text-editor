import collections
import unittest
from unittest.mock import patch

from personal_data import LINKS, NOTES, TAGS, plan_personal_data


def tag(ident, owner, father=None):
    return {
        "id": ident, "name": f"tag-{ident}", "status": "1", "order_id": ident,
        "description": None, "father_id": father, "create_by": owner, "update_by": owner,
        "create_time": None, "update_time": None,
    }


def note(ident, owner):
    return {"id": ident, "title": f"note-{ident}", "status": "3", "create_by": owner, "update_by": owner}


def link(ident, tag_id, note_id, kind="sticky"):
    return {"id": ident, "tag_type": kind, "tag_id": tag_id, "source_id": note_id}


class Fixture:
    def __init__(self, source, mappings=None, excluded=None):
        self.source, self.target, self.dst = source, None, {}
        self.options = {"personalData": {"idMappings": mappings or {}}, "exclude": excluded or {}}
        self.skipped = collections.Counter()
        self.warnings, self.errors = [], []

    def source_rows(self, table, _columns):
        return [row for row in self.source.get(table, []) if row["id"] not in self.options["exclude"].get(table, ())]

    def issue(self, table, source_id, reason, **details):
        self.errors.append((table, source_id, reason, details))


class PersonalDataTest(unittest.TestCase):
    def run_plan(self, source, target=None, mappings=None, excluded=None):
        fixture = Fixture(source, mappings, excluded)
        with patch("personal_data.read", side_effect=lambda _db, _shape, table, _cols: (target or {}).get(table, [])):
            result = plan_personal_data(fixture, {
                "old": {"target_name": "renamed"}, "other": {"target_name": "other"},
            }, {"personalTags": True, "stickyNotes": True})
        return fixture, result

    def test_owner_parent_and_both_relation_ids_are_mapped(self):
        source = {TAGS: [tag(2, "old", 3), tag(3, "old"), tag(4, "other")],
                  NOTES: [note(5, "old")],
                  LINKS: [link(6, 2, 5), link(7, 4, 5), link(8, 2, 5, "article"), link(9, 12, 5)]}
        planner, result = self.run_plan(source, mappings={TAGS: {3: 30, 2: 20}, NOTES: {5: 50}})
        self.assertEqual([(r.target_id, r.fields["father_id"]) for r in result.tags], [(30, None), (20, 30), (4, None)])
        self.assertEqual(result.notes[0].fields["status"], "3")
        self.assertEqual(result.notes[0].fields["create_by"], "renamed")
        self.assertEqual(result.links[0].fields, {"tag_type": "sticky", "tag_id": 20, "source_id": 50})
        self.assertEqual(len(result.links), 1)
        self.assertEqual(len(planner.warnings), 2)
        self.assertFalse(planner.errors)

    def test_conflicts_block_and_existing_logical_link_is_reused(self):
        source = {TAGS: [tag(2, "old")], NOTES: [note(5, "old")], LINKS: [link(6, 2, 5)]}
        planner, _ = self.run_plan(source, {TAGS: [tag(2, "other")]})
        self.assertEqual(planner.errors[0][0:2], (TAGS, 2))
        planner, result = self.run_plan(source, {LINKS: [link(60, 2, 5)]})
        self.assertEqual(result.links[0].target_id, 60)
        self.assertFalse(planner.errors)

    def test_cycle_is_rejected_and_excluded_tree_is_not_attached_to_root(self):
        source = {TAGS: [tag(1, "old", 2), tag(2, "old", 1), tag(3, "old"), tag(4, "old", 3)],
                  NOTES: [note(5, "old")], LINKS: [link(6, 4, 5)]}
        planner, result = self.run_plan(source, excluded={TAGS: [3]})
        self.assertIn("cycle", planner.errors[0][2])
        self.assertFalse(result.tags)
        self.assertFalse(result.links)


if __name__ == "__main__":
    unittest.main()
