package fr.xyness.XCore.Database;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

/** Conditions in parentheses, and the order of their values. */
class QueryBuilderGroupTest {

    private static QueryBuilder query() {
        return new QueryBuilder(null, fr.xyness.XCore.API.DatabaseType.SQLITE, Runnable::run, "players");
    }

    @Test
    void groupIsWrittenInParentheses() {
        QueryBuilder.SqlAndParams built = query().select("*").where("server", "s1")
                .whereGroup(g -> g.where("a", 1).or().where("b", ">", 2))
                .buildSql();
        assertEquals("SELECT * FROM players WHERE server = ? AND (a = ? OR b > ?)", built.sql());
        assertEquals(List.of("s1", 1, 2), built.params());
    }

    @Test
    void ungroupedOrIsUnchanged() {
        QueryBuilder.SqlAndParams built = query().select("*").where("a", 1).or().where("b", 2).where("c", 3).buildSql();
        assertEquals("SELECT * FROM players WHERE a = ? OR b = ? AND c = ?", built.sql());
    }

    @Test
    void groupAfterOr() {
        QueryBuilder.SqlAndParams built = query().select("*").where("a", 1).or()
                .whereGroup(g -> g.where("b", 2).whereIn("c", List.of(3, 4))).buildSql();
        assertEquals("SELECT * FROM players WHERE a = ? OR (b = ? AND c IN (?, ?))", built.sql());
        assertEquals(List.of(1, 2, 3, 4), built.params());
    }
}
