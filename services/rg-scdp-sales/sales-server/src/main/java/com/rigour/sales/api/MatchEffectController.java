package com.rigour.sales.api;

import com.rigour.merchant.api.v1.model.MatchCorrection;
import com.rigour.merchant.api.v1.model.PersonLink.*;
import com.rigour.sales.application.service.MatchEffectReceiver;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
public class MatchEffectController {
    private final MatchEffectReceiver receiver;
    public MatchEffectController(MatchEffectReceiver receiver){this.receiver=receiver;}
    @PostMapping(MatchCorrection.SALES)
    public ResponseEntity<Receipt> receive(@RequestBody Envelope request){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(receiver.receive(request));
    }
}
