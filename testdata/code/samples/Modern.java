package com.example.orders;

import java.util.List;
import org.springframework.stereotype.Service;

public sealed interface Shape permits Circle, Square {
}

record Circle(double radius) implements Shape {
    Circle {
        if (radius < 0) throw new IllegalArgumentException("radius");
    }
}

record Square(double side) implements Shape {
}

@Service
class AreaService {
    private final List<Shape> cache = new java.util.ArrayList<>();

    double area(Shape shape) {
        return switch (shape) {
            case Circle c when c.radius() > 100 -> Double.MAX_VALUE;
            case Circle(double r) -> Math.PI * r * r;
            case Square(var side) -> side * side;
        };
    }

    String describe(Object o) {
        if (o instanceof Circle(double r) && r > 0) {
            return """
                circle %s
                """.formatted(r);
        }
        var text = o.toString();
        return text;
    }

    <T extends Shape> List<T> filter(Class<T> type) {
        return cache.stream().filter(type::isInstance).map(type::cast).toList();
    }
}
