package edu.cwru.openbench.requests;

import java.util.List;

/**
 * How a text a user reads names a line: by its number, its position in its own Request counted
 * from 1 in ascending line id, as the Request's screen numbers its lines ("Line 2"), never by the
 * line's database id. A line of another Request, such as the Priority line that Bumps this one, has
 * its number in that Request. Used for history notes, notifications, and refusal messages alike.
 */
final class LineNumbers {

    private LineNumbers() {}

    /** The line's number among its Request's lines, which must all be given, in any order. */
    static int of(List<RequestLineRow> requestLines, RequestLineRow line) {
        if (requestLines.stream().noneMatch(row -> row.id().equals(line.id()))) {
            throw new IllegalArgumentException("Line " + line.id() + " is not among the given lines.");
        }
        return (int) requestLines.stream().filter(row -> row.id() <= line.id()).count();
    }
}
