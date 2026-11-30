/**
 * Showcase: the final demo's world (issue #39), only under the Spring profiles {@code demo} and
 * {@code showcase} together. At start-up on a fresh demo database it signs in as the demo Members
 * and creates a history of Requests, Loans, a Release, and Suggestions through the application
 * services, so the dashboard has data and the demo storyline needs no preparation. Sits above every
 * module and depends on Requests, Members, and Inventory; no module depends on it.
 */
package edu.cwru.openbench.showcase;
