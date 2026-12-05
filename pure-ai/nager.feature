Feature: Nager.Date API V3 - EP and BVA Test Suite
  # 測試來源：Nagerswagger.json + odg(3).json
  # 測試方法：等價劃分（EP）、邊界值分析（BVA）、Enum 列舉測試
  # API Base URL：https://date.nager.at
  # ODG 共 8 個操作；本檔案涵蓋全部 8 個操作

  Background:
    * url 'https://date.nager.at'
    * configure connectTimeout = 10000
    * configure readTimeout = 20000
    * configure headers = { Accept: 'application/json' }

  @smoke @version
  Scenario: [EP-01] 取得 API 版本資訊
    Given path 'api/v3/Version'
    When method get
    Then status 200
    And match response == '#object'
    And match response.name == '#string'
    And match response.version == '#string'

  @smoke @country @ep
  Scenario: [EP-02] 取得所有支援的國家
    Given path 'api/v3/AvailableCountries'
    When method get
    Then status 200
    And match response == '#[]'
    # 清單可能隨 API 更新，因此不固定國家總數
    And match each response contains { countryCode: '#string', name: '#string' }

  @country @ep @enum
  Scenario Outline: [EP-03] 使用有效的國家代碼取得國家資訊
    Given path 'api/v3/CountryInfo', '<countryCode>'
    When method get
    Then status 200
    And match response == '#object'
    And match response.countryCode == '<countryCode>'
    And match response.commonName == '#string'
    And match response.officialName == '#string'
    And match response.region == '#string'

    Examples:
      | countryCode |
      | US          |
      | DE          |
      | JP          |

  @country @negative @ep
  Scenario: [EP-04] 使用不存在的國家代碼
    Given path 'api/v3/CountryInfo', 'XX'
    When method get
    Then status 404

  @holiday @ep @enum
  Scenario Outline: [EP-05] 依國家代碼取得未來 365 天國定假日
    Given path 'api/v3/NextPublicHolidays', '<countryCode>'
    When method get
    Then status 200
    And match response == '#[]'
    And match each response contains { countryCode: '#string', name: '#string', localName: '#string', types: '#array' }

    Examples:
      | countryCode |
      | US          |
      | DE          |
      | JP          |

  @holiday @ep
  Scenario: [EP-06] 取得全球未來七天的國定假日
    Given path 'api/v3/NextPublicHolidaysWorldwide'
    When method get
    Then status 200
    And match response == '#[]'
    # 此 API 不接受任何參數，驗證回傳型態即可

  @holiday @ep @enum
  Scenario Outline: [EP-07] 依年份與國家代碼查詢國定假日
    Given path 'api/v3/PublicHolidays', '<year>', '<countryCode>'
    When method get
    Then status 200
    And match response == '#[]'
    And match each response contains { countryCode: '#string', name: '#string', localName: '#string', types: '#array' }

    Examples:
      | year | countryCode |
      | 2023 | US          |
      | 2023 | DE          |
      | 2023 | JP          |

  @holiday @bva
  Scenario Outline: [EP-08/BVA] 國定假日年份邊界與超出範圍測試
    Given path 'api/v3/PublicHolidays', '<year>', 'DE'
    When method get
    # Swagger 定義 year minimum=0、maximum=20300。
    # 對邊界/越界值不假設伺服器一定執行 OpenAPI 驗證，接受文件化的常見結果。
    Then assert responseStatus == 200 || responseStatus == 400 || responseStatus == 404

    Examples:
      | year  | case              |
      | 0     | minimum           |
      | 1     | minimum plus one  |
      | 20300 | maximum           |
      | 20301 | above maximum     |

  @holiday @negative @ep
  Scenario: [EP-09] 使用未知國家代碼查詢國定假日
    Given path 'api/v3/PublicHolidays', '2023', 'XX'
    When method get
    Then status 404

  @long-weekend @ep @enum
  Scenario Outline: [EP-10] 使用不同 availableBridgeDays 列舉值查詢連續假期
    Given path 'api/v3/LongWeekend', '2023', 'DE'
    And param availableBridgeDays = <bridgeDays>
    When method get
    Then status 200
    And match response == '#[]'

    Examples:
      | bridgeDays |
      | 0          |
      | 1          |
      | 2          |

  @long-weekend @ep @enum
  Scenario Outline: [EP-11] 使用 Swagger 定義的 subdivisionCode 列舉值
    Given path 'api/v3/LongWeekend', '2023', '<countryCode>'
    And param subdivisonCode = '<subdivisionCode>'
    When method get
    Then status 200
    And match response == '#[]'

    Examples:
      | countryCode | subdivisionCode |
      | DE          | DE-BW            |
      | US          | CA-BC            |

  @long-weekend @bva
  Scenario Outline: [EP-12] availableBridgeDays 邊界值測試
    Given path 'api/v3/LongWeekend', '2023', 'DE'
    And param availableBridgeDays = <bridgeDays>
    When method get
    # Swagger 定義 minimum=-12、maximum=12；列舉值另為 0、1、2。
    Then assert responseStatus == 200 || responseStatus == 400

    Examples:
      | bridgeDays | case             |
      | -12        | minimum          |
      | -11        | minimum plus one |
      | 11         | maximum minus one|
      | 12         | maximum          |

  @long-weekend @bva @negative
  Scenario Outline: [EP-13] availableBridgeDays 超出邊界
    Given path 'api/v3/LongWeekend', '2023', 'DE'
    And param availableBridgeDays = <bridgeDays>
    When method get
    Then assert responseStatus == 200 || responseStatus == 400

    Examples:
      | bridgeDays |
      | -13        |
      | 13         |

  @long-weekend @bva
  Scenario Outline: [EP-14] LongWeekend 年份邊界測試
    Given path 'api/v3/LongWeekend', '<year>', 'DE'
    When method get
    Then assert responseStatus == 200 || responseStatus == 400 || responseStatus == 404

    Examples:
      | year  | case              |
      | 0     | minimum           |
      | 1     | minimum plus one  |
      | 20300 | maximum           |
      | 20301 | above maximum     |

  @long-weekend @negative @ep
  Scenario: [EP-15] LongWeekend 使用未知國家代碼
    Given path 'api/v3/LongWeekend', '2023', 'XX'
    When method get
    Then assert responseStatus == 400 || responseStatus == 404

  @today-holiday @ep @enum
  Scenario Outline: [EP-16] 使用不同國家代碼與 UTC offset 列舉值檢查今日是否放假
    Given path 'api/v3/IsTodayPublicHoliday', '<countryCode>'
    And param offset = <offset>
    When method get
    # 此端點以 200 表示今日是假日，以 204 表示今日不是假日。
    Then assert responseStatus == 200 || responseStatus == 204

    Examples:
      | countryCode | offset |
      | US          | -12    |
      | DE          | 0      |
      | JP          | 12     |

  @today-holiday @ep @enum
  Scenario Outline: [EP-17] 使用 Swagger 定義的 countyCode 列舉值
    Given path 'api/v3/IsTodayPublicHoliday', '<countryCode>'
    And param countyCode = '<countyCode>'
    When method get
    Then assert responseStatus == 200 || responseStatus == 204

    Examples:
      | countryCode | countyCode |
      | US          | US-TX      |
      | DE          | CA-ON      |

  @today-holiday @bva
  Scenario Outline: [EP-18] UTC offset 邊界值測試
    Given path 'api/v3/IsTodayPublicHoliday', 'DE'
    And param offset = <offset>
    When method get
    # Swagger 定義 offset minimum=-12、maximum=12。
    Then assert responseStatus == 200 || responseStatus == 204 || responseStatus == 400

    Examples:
      | offset | case             |
      | -12    | minimum          |
      | -11    | minimum plus one |
      | 11     | maximum minus one|
      | 12     | maximum          |

  @today-holiday @bva @negative
  Scenario Outline: [EP-19] UTC offset 超出邊界
    Given path 'api/v3/IsTodayPublicHoliday', 'DE'
    And param offset = <offset>
    When method get
    Then assert responseStatus == 200 || responseStatus == 204 || responseStatus == 400

    Examples:
      | offset |
      | -13    |
      | 13     |

  @today-holiday @negative @ep
  Scenario: [EP-20] 使用未知國家代碼檢查今日是否放假
    Given path 'api/v3/IsTodayPublicHoliday', 'XX'
    When method get
    Then status 404

  @odg-workflow @integration
  Scenario: [ODG-01] 依照 ODG 操作依賴執行國家與假日查詢流程
    # ODG 的核心關聯包含 CountryInfo、NextPublicHolidays、
    # PublicHolidays、IsTodayPublicHoliday、LongWeekend 等操作。
    # 先取得國家清單，再以有效國家代碼執行下游操作。
    Given path 'api/v3/AvailableCountries'
    When method get
    Then status 200
    And match response == '#[]'
    And match each response contains { countryCode: '#string', name: '#string' }
    * def countryCodes = karate.map(response, function(x){ return x.countryCode })
    * match countryCodes contains 'DE'

    Given path 'api/v3/CountryInfo', 'DE'
    When method get
    Then status 200
    And match response.countryCode == 'DE'

    Given path 'api/v3/NextPublicHolidays', 'DE'
    When method get
    Then status 200
    And match response == '#[]'

    Given path 'api/v3/PublicHolidays', '2023', 'DE'
    When method get
    Then status 200
    And match response == '#[]'

    Given path 'api/v3/LongWeekend', '2023', 'DE'
    And param availableBridgeDays = 1
    When method get
    Then status 200
    And match response == '#[]'

    Given path 'api/v3/IsTodayPublicHoliday', 'DE'
    And param offset = 0
    When method get
    Then assert responseStatus == 200 || responseStatus == 204
