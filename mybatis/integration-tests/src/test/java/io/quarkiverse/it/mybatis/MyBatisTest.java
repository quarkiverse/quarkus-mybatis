package io.quarkiverse.it.mybatis;

import static org.hamcrest.core.Is.is;

import org.junit.jupiter.api.Test;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;

@QuarkusTest
class MyBatisTest extends BaseMyBatisTestCase {

    @Test
    void test() {
        runTest();
    }

    @Test
    void rolledBackUserIsNotCached() {
        RestAssured.when().post("/mybatis/user/709/rollback").then().statusCode(200).body("name", is("Uncommitted"));
        RestAssured.when().get("/mybatis/user/dynamic/709").then().statusCode(204);
    }
}
