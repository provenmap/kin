CREATE TABLE orders(
  id VARCHAR(32) PRIMARY KEY,
  status VARCHAR(32) NOT NULL
);
INSERT INTO orders (id, status) VALUES ('R-1042', 'delivered');
