package com.dskroba.vpn.principal;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

@Service
public class PrincipalServiceImpl implements PrincipalService {
    private final PrincipalRepository principalRepository;

    @Autowired
    public PrincipalServiceImpl(PrincipalRepository principalRepository) {
        this.principalRepository = principalRepository;
    }

    @Override
    public Principal savePrincipal(Principal principal) {
        return principalRepository.savePrincipal(principal);
    }

    @Override
    public Principal getPrincipal(long id) {
        return principalRepository.getByTelegramId(id);
    }

    @Override
    public List<Principal> getAllPrincipals() {
        return principalRepository.getPrincipals().stream()
                .filter(Objects::nonNull)
                .filter(principal -> principal.key() != null && principal.key().isResolved())
                .toList();
    }
}
