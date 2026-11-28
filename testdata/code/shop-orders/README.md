# shop-orders

Сервис заказов интернет-магазина Shop. Принимает заказы, резервирует оплату в сервисе payments и публикует события в Kafka.

## Запуск

```bash
./gradlew bootRun
```

Нужны PostgreSQL и Kafka; для разработки поднимаются через `docker compose up`.
