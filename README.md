# books-server

[![CI](https://github.com/edenbager/books-server/actions/workflows/ci.yml/badge.svg)](https://github.com/edenbager/books-server/actions/workflows/ci.yml)

A REST API for managing a book collection, built in Java without a web framework. It supports full CRUD, filtering and request logging, and runs in Docker. Built for my Kaplat course.

**Stack:** Java 17 · `com.sun.net.httpserver` · Gson · Docker

## Run

```bash
docker build -t books-server .
docker run --rm -p 8574:8574 books-server
```

Check that it's up:

```bash
curl localhost:8574/books/health
```

## Endpoints

| Method | Path | Description |
|---|---|---|
| GET | `/books/health` | Health check, returns `OK` |
| GET | `/books/total` | Number of books, as `{"result": n}` |
| GET | `/books` | List of books, as `{"result": [...]}` |
| POST | `/book` | Create a book, returns `{"result": id}` |
| GET | `/book` | Get one book by id |
| PUT | `/book` | Update a book's price |
| DELETE | `/book` | Delete a book |
| GET / PUT | `/logs/level` | Read or change a logger's level |

### Creating a book

```bash
curl -X POST localhost:8574/book -H "Content-Type: application/json" \
  -d '{"title":"Dune","author":"Frank Herbert","year":1965,"price":50,"genres":["SCI_FI"]}'
```

Validation errors return `409` with `{"errorMessage": "..."}`:
- a book with the same title already exists (case-insensitive)
- year outside 1940-2100
- price of 0 or less

Invalid JSON, missing fields, a `year` or `price` that isn't a whole number (`"1965"` in quotes is text) or is too big for an `int`, an empty genre list, or a genre outside the accepted list return `400`.

### Reading, updating and deleting a book

| Method | Path | Success | Errors |
|---|---|---|---|
| GET | `/book?id=1` | `200`, the book object | `404` unknown id, `400` bad id |
| PUT | `/book?id=1&price=60` | `200`, the **old** price | `404` unknown id, `409` price ≤ 0, `400` bad params |
| DELETE | `/book?id=1` | `200`, number of books left | `404` unknown id, `400` bad id |

Example response of `GET /book?id=1`:

```json
{"result":{"id":1,"title":"Dune","author":"Frank Herbert","price":50,"year":1965,"genres":["SCI_FI"]}}
```

## Filtering

`GET /books` and `GET /books/total` accept the same optional filters, combined with AND. `/books` returns the matching books sorted by title; `/books/total` returns only the count.

| Parameter | Meaning |
|---|---|
| `author` | exact match, case-insensitive |
| `price-bigger-than` / `price-less-than` | inclusive bounds, whole numbers |
| `year-bigger-than` / `year-less-than` | inclusive bounds, whole numbers |
| `genres` | comma-separated, matches books having any of them; only `SCI_FI`, `NOVEL`, `HISTORY`, `MANGA`, `ROMANCE` and `PROFESSIONAL` are accepted |

```bash
curl "localhost:8574/books?price-bigger-than=50&author=frank%20herbert"
```

Invalid numbers, unknown genres or a `genres` filter with no genre in it return `400`.

Any other path returns `404`. A request body over 10 MB returns `413`. A request or a reply that takes more than 30 seconds is cut off.

## Logging

Two loggers, `request-logger` and `books-logger`, with levels `ERROR`, `INFO` and `DEBUG`. Book events are written to `logs/books.log`. The level can be changed while the server is running:

```bash
curl "localhost:8574/logs/level?logger-name=books-logger"
curl -X PUT "localhost:8574/logs/level?logger-name=books-logger&logger-level=DEBUG"
```

## Tests

78 tests (JUnit 4). Most start the real server on a free port and call it over HTTP. They cover create, read, update and delete, every validation error, filtering and sorting, logger levels, and the query-parsing helpers. They also pin down a bug: an unknown genre used to be accepted on create, and the book could then never be found by the genre filter.

`EdgeCasesTest` holds the bugs found in a later review: a price of 19.99 was stored as 19, an author with `+`, `&` or `%` broke the filter, `/bookshop` answered like `/books`, one stalled client blocked everyone, broken JSON was accepted, and a line break in a title could forge a log line. It also made replies on an open connection faster, from about 44 ms to 1 ms.

`SmallMistakesTest` came from a check of the tests themselves: 24 small mistakes were put into the server on purpose, one at a time, and the tests noticed 13. These tests notice the other 11.

`LimitsTest` sends requests that are too big, nested thousands of levels deep, or half empty. A few huge requests at once used to fill the memory, and a deeply nested title got no answer at all. A few bodies made only of brackets stopped the server for good. The tests run with 256 MB of memory, so a request that takes too much fails a test. It also checks that a Hebrew title comes back the same, and that the setting that makes replies fast really works.

```bash
mvn test
```

GitHub Actions runs the tests on every pull request and every push to `main`, then builds the Docker image and checks `/books/health` in the running container.

## What I'd improve

- **Persist the data.** Books live in memory and disappear on restart.
- **Split the single file.** All the code is in one class. Separating handlers, filtering and logging would make it easier to read and test.
