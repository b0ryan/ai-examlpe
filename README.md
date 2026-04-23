# Education Lottery API

REST API for a basic lottery system without web frameworks.

## Features

- user registration and login (bearer token authentication);
- draw creation;
- active draws list;
- ticket creation;
- winning combination generation;
- ticket result check;
- ticket statuses: `WIN` / `LOSE` (and `PENDING` before result generation);
- invoice entity (`PAID`) for ticket purchase.

## Data model

- `users`
- `draws`
- `draw_results`
- `tickets`
- `invoices`
- `auth_tokens`

## Run in Docker

```bash
docker compose up --build
```

API base URL: `http://localhost:8080/api`

## Endpoints

- `POST /auth/register`
  - body: `{ "username": "user1", "password": "pass123" }`
- `POST /auth/login`
  - body: `{ "username": "user1", "password": "pass123" }`
  - response includes `token`
- `POST /draws` (auth required)
  - body: `{ "title": "Draw #1" }`
- `GET /draws/active`
- `POST /tickets` (auth required)
  - body: `{ "drawId": 1, "numbers": [1, 2, 3, 4, 5], "paymentAmount": 100 }`
- `POST /draws/{id}/generate-result` (auth required)
- `GET /tickets/{id}/result` (auth required)
- `GET /tickets/my` (auth required)

## Auth header

```text
Authorization: Bearer <token>
```
