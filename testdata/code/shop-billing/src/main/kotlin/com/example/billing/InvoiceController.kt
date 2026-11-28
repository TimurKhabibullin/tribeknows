package com.example.billing

import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.util.UUID

@RestController
@RequestMapping("/api/v1/invoices")
class InvoiceController(private val service: InvoiceService) {

    data class IssueRequest(val orderId: UUID, val amount: BigDecimal)

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    fun issue(@RequestBody request: IssueRequest): Invoice = service.issue(request.orderId, request.amount)

    @PostMapping("/{id}/paid")
    fun markPaid(@PathVariable id: UUID): Invoice = service.markPaid(id)
}
