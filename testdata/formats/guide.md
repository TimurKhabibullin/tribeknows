---
owner: platform-team
---
# Руководство по API

Все публичные API сервисов версионируются через префикс пути `/api/v1`.

## Ошибки

Ошибки возвращаются в формате RFC 7807 (`application/problem+json`).

- `400` — ошибка валидации, поле `errors` содержит список полей
- `404` — ресурс не найден
- `409` — конфликт версий при оптимистичной блокировке

## Пагинация

Списки отдаются страницами: параметры `page` и `size`, размер по умолчанию 20, максимум 200.

```kotlin
@GetMapping
fun list(@RequestParam page: Int = 0, @RequestParam size: Int = 20): Page<OrderDto> =
    service.list(PageRequest.of(page, size.coerceAtMost(200))).map(mapper::toDto)
```

| Параметр | По умолчанию | Максимум |
|---|---|---|
| page | 0 | — |
| size | 20 | 200 |
