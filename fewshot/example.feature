Feature: Example API

  Background:
    * url 'http://localhost:9000/v1'

  #001
  Scenario Outline: List records with valid limit
    Given path '/records'
    And param limit = '<limit>'
    When method get
    Then match [200, 201, 202, 204] contains responseStatus
    Examples:
      | limit |
      | 50    |
      | 1     |
      | 2     |
      | 99    |
      | 100   |

  #002
  Scenario Outline: List records with invalid limit
    Given path '/records'
    And param limit = '<limit>'
    When method get
    Then match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus
    Examples:
      | limit |
      | 0     |
      | 101   |
      | -1    |
      | abc   |
      | 1.5   |

  #003
  Scenario Outline: Create a record with valid body
    Given path '/records'
    And request { "title": "<title>", "size": <size> }
    When method post
    Then match [200, 201, 202, 204] contains responseStatus
    Examples:
      | title                | size |
      | abcdefghij           | 5    |
      | a                    | 5    |
      | aaaaaaaaaaaaaaaaaaaa | 5    |
      | abcdefghij           | 0    |
      | abcdefghij           | 10   |

  #004
  Scenario Outline: Create a record with invalid body
    Given path '/records'
    And request { "title": "<title>", "size": <size> }
    When method post
    Then match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus
    Examples:
      | title                 | size  |
      | aaaaaaaaaaaaaaaaaaaaa | 5     |
      | abcdefghij            | -1    |
      | abcdefghij            | 11    |
      | abcdefghij            | "abc" |
      | abcdefghij            | 1.5   |

  #005
  Scenario Outline: Get a record with invalid id
    Given path '/records/<recordId>'
    When method get
    Then match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus
    Examples:
      | recordId |
      | 0        |
      | -1       |
      | abc      |
      | 1.5      |
      | 999999   |

  #006
  Scenario: Get a record that was just created
    Given path '/records'
    And request { "title": "abcdefghij", "size": 5 }
    When method post
    Then match [200, 201, 202, 204] contains responseStatus
    * def recordId = response.id
    Given path '/records/' + recordId
    When method get
    Then match [200, 201, 202, 204] contains responseStatus

  #007
  Scenario: Delete a record that was just created
    Given path '/records'
    And request { "title": "abcdefghij", "size": 5 }
    When method post
    Then match [200, 201, 202, 204] contains responseStatus
    * def recordId = response.id
    Given path '/records/' + recordId
    When method delete
    Then match [200, 201, 202, 204] contains responseStatus

  #008
  Scenario Outline: Delete a record with invalid id
    Given path '/records/<recordId>'
    When method delete
    Then match [400, 401, 403, 404, 405, 406, 409, 410, 413, 414, 415, 422, 429, 431] contains responseStatus
    Examples:
      | recordId |
      | 0        |
      | -1       |
      | abc      |
      | 1.5      |
      | 999999   |

  #009
  Scenario: Get service status
    Given path '/status'
    When method get
    Then match [200, 201, 202, 204] contains responseStatus
