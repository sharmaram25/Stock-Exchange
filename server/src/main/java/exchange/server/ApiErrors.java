package exchange.server;

import exchange.core.ExchangeUnavailableException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
class ApiErrors {
    record Body(String code, String message) {}

    @ExceptionHandler
    ResponseEntity<Body> refused(ApiException e) {
        return ResponseEntity.status(e.status()).body(new Body(e.code(), e.getMessage()));
    }

    @ExceptionHandler
    ResponseEntity<Body> unavailable(ExchangeUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(new Body("EXCHANGE_UNAVAILABLE", e.getMessage()));
    }

    @ExceptionHandler
    ResponseEntity<Body> historyDown(DataAccessException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new Body("HISTORY_UNAVAILABLE", "History is unavailable right now. Trading still works."));
    }

    @ExceptionHandler({
        HttpMessageNotReadableException.class,
        MissingRequestHeaderException.class,
        MethodArgumentTypeMismatchException.class
    })
    ResponseEntity<Body> malformed(Exception e) {
        return ResponseEntity.badRequest().body(new Body("MALFORMED_REQUEST", "The request is not valid."));
    }
}
