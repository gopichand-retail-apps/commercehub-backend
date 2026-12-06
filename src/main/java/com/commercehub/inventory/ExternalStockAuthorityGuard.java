package com.commercehub.inventory;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@DependsOnDatabaseInitialization
public class ExternalStockAuthorityGuard implements InitializingBean {
  private final JdbcTemplate jdbc;
  private final ObjectProvider<ExternalStockHoldPort> holdPortProvider;

  public ExternalStockAuthorityGuard(
      JdbcTemplate jdbc,
      ObjectProvider<ExternalStockHoldPort> holdPortProvider) {
    this.jdbc = jdbc;
    this.holdPortProvider = holdPortProvider;
  }

  @Override
  public void afterPropertiesSet() {
    Boolean externalBusiness = jdbc.queryForObject(
        "SELECT EXISTS (SELECT 1 FROM business WHERE stock_authority = 'EXTERNAL')",
        Boolean.class);
    if (Boolean.TRUE.equals(externalBusiness) && holdPortProvider.getIfAvailable() == null) {
      throw new IllegalStateException(
          "Businesses configured with EXTERNAL stock authority require an ExternalStockHoldPort bean");
    }
  }
}
