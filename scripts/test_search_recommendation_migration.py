"""Verify the v4 search-cache repair using the shipped Room schema and SQL."""
import json
import re
import sqlite3
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
ROOM = ROOT / "app/schemas/com.shaterguy.fc2weeklyranker.search.SearchDatabase"
STORE = ROOT / "app/src/main/java/com/shaterguy/fc2weeklyranker/search/SearchStore.kt"


class SearchRecommendationMigrationTest(unittest.TestCase):
    def test_invalidates_only_recommendations_and_accepts_lower_verified_value(self):
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        source = STORE.read_text()
        schema = json.loads((ROOM / "4.json").read_text())["database"]
        for entity in schema["entities"]:
            db.execute(entity["createSql"].replace("\u0024{TABLE_NAME}", entity["tableName"]))
        db.execute(
            "INSERT INTO search_session (slot,token,query,baseUrl,status,nextPage,totalPages,errorMessage,updatedAtEpochMillis,sourceKey) "
            "VALUES (1,'token','fixture','https://example.test','RUNNING',4,7,NULL,42,'FC2')"
        )
        db.execute(
            "INSERT INTO search_results (sessionToken,postId,url,title,sequence,occurrenceCount,commentCount,recommendationCount) "
            "VALUES ('token','123','https://example.test/123','Fixture',7,9,11,312026),"
            "('token','456','https://example.test/456','Other',8,10,12,2026)"
        )
        session = db.execute("SELECT * FROM search_session").fetchall()
        kept = db.execute(
            "SELECT sessionToken,postId,url,title,sequence,occurrenceCount,commentCount FROM search_results ORDER BY postId"
        ).fetchall()
        migration = re.search(r"MIGRATION_4_5\s*=\s*object\s*:\s*Migration\(4,\s*5\).*?execSQL\(\"([^\"]+)\"\)", source, re.S)[1]
        update = re.search(r'"""\s*(UPDATE search_results\s+SET occurrenceCount.*?WHERE sessionToken = :token AND postId = :postId)\s*"""', source, re.S)[1]
        db.execute(migration)
        self.assertEqual(db.execute("SELECT * FROM search_session").fetchall(), session)
        self.assertEqual(db.execute(
            "SELECT sessionToken,postId,url,title,sequence,occurrenceCount,commentCount FROM search_results ORDER BY postId"
        ).fetchall(), kept)
        self.assertEqual(db.execute("SELECT recommendationCount FROM search_results ORDER BY postId").fetchall(), [(None,), (None,)])
        db.execute(update, {"token": "token", "postId": "123", "delta": 1, "comments": 10, "recommendations": 31})
        self.assertEqual(db.execute(
            "SELECT occurrenceCount, commentCount, recommendationCount FROM search_results WHERE postId = '123'"
        ).fetchone(), (10, 11, 31))


if __name__ == "__main__":
    unittest.main()
