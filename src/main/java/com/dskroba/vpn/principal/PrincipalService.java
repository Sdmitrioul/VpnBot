package com.dskroba.vpn.principal;

import java.util.List;

public interface PrincipalService {
    Principal savePrincipal(Principal principal);

    /**
     * @return the principal or {@code null} when it is not stored
     */
    Principal getPrincipal(long id);

    List<Principal> getAllPrincipals();
}
