import unittest
from types import SimpleNamespace
from unittest.mock import Mock, patch

from migrate import verify_import
from plan import TARGET_COLUMNS
from storage import Store


class TargetSecuritySchemaTest(unittest.TestCase):
    def setUp(self):
        shape = {table: dict.fromkeys(columns) for table, columns in TARGET_COLUMNS.items()}
        shape["arte_rbac_user"]["security_epoch"] = dict(column_type="bigint", nullable="NO", column_default="0", extra="")
        shape["arte_platform_audit"]["details"] = dict(column_type="json", nullable="YES", column_default=None, extra="")
        self.store = Store(SimpleNamespace(options={"source": {"localDateTimeZone": "UTC"}},
                                           target=object(), bridge=object(), dst=shape))

    def test_missing_account_security_columns_block_before_migration(self):
        for table, column in (("arte_rbac_user", "security_epoch"), ("arte_platform_audit", "details")):
            with self.subTest(column=column), patch("storage.query") as query:
                columns = self.store.planner.dst[table]
                definition = columns.pop(column)
                try:
                    with self.assertRaisesRegex(ValueError, f"missing {column}"):
                        self.store.ensure_target()
                    query.assert_not_called()
                finally:
                    columns[column] = definition

    def test_wrong_security_column_definitions_block(self):
        epoch = self.store.planner.dst["arte_rbac_user"]["security_epoch"]
        for fields in (dict(column_type="bigint unsigned"), dict(nullable="YES"),
                       dict(column_default="1"), dict(extra="VIRTUAL GENERATED")):
            with self.subTest(fields=fields), patch.dict(epoch, fields):
                with self.assertRaisesRegex(ValueError, "security_epoch must be signed BIGINT"):
                    self.store.ensure_target()
        details = self.store.planner.dst["arte_platform_audit"]["details"]
        for fields in (dict(column_type="text"), dict(nullable="NO"), dict(column_default="null")):
            with self.subTest(fields=fields), patch.dict(details, fields):
                with self.assertRaisesRegex(ValueError, "details must be nullable JSON"):
                    self.store.ensure_target()

    def test_requires_enforced_nonnegative_constraint(self):
        with patch("storage.query", return_value=[{"has_epoch_check": 0}]):
            with self.assertRaisesRegex(ValueError, "enforced nonnegative"):
                self.store.ensure_target()
        template = {"version": 1}
        with patch("storage.query", side_effect=[[{"has_epoch_check": 1}], [template]]):
            self.store.ensure_target()
        self.assertEqual(template, self.store.template)


class InitialAccountEpochTest(unittest.TestCase):
    def setUp(self):
        self.accounts = {
            "imported": dict(id=1, target_id=101, target_name="imported", subject="new-subject", scope=None, new=True),
            "mapped": dict(id=2, target_id=102, target_name="mapped", subject="mapped-subject", scope=None, new=False),
        }
        self.rows = {
            101: {"user_name": "imported", "security_epoch": 0},
            102: {"user_name": "mapped", "security_epoch": 8},
        }
        self.store = Mock()
        self.store.planner.errors = []
        self.store.get.side_effect = lambda table, keys: (
            self.rows[keys["id"]] if table == "arte_rbac_user" else {"retired_at": None}
        )

    def test_apply_checks_only_new_accounts(self):
        self.assertEqual({"accounts": 2, "initial_account_epochs": 1},
                         verify_import(self.store, self.accounts, [], [], check_initial_epochs=True))
        self.store.planner.issue.assert_not_called()
        self.assertEqual(8, self.rows[102]["security_epoch"])

    def test_nonzero_new_epoch_blocks_apply_but_can_be_verified_afterward(self):
        self.rows[101]["security_epoch"] = 1
        verify_import(self.store, self.accounts, [], [], check_initial_epochs=True)
        self.store.planner.issue.assert_called_once_with("arte_rbac_user", 1, "New target account security_epoch must be 0",
                                                        target_id=101)
        self.store.planner.issue.reset_mock()
        self.assertEqual({"accounts": 2}, verify_import(self.store, self.accounts, [], []))
        self.store.planner.issue.assert_not_called()
